package com.sven.cardesk.network

import com.google.gson.Gson
import okhttp3.OkHttpClient
import retrofit2.Retrofit
import retrofit2.converter.gson.GsonConverterFactory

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

    fun retrofit(baseUrl: String): Retrofit = Retrofit.Builder()
        .baseUrl(baseUrl)
        .client(okHttpClient)
        .addConverterFactory(GsonConverterFactory.create(Gson()))
        .build()
}
