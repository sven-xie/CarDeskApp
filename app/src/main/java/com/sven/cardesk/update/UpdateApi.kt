package com.sven.cardesk.update

import com.google.gson.annotations.SerializedName
import com.sven.cardesk.account.AppConfig
import com.sven.cardesk.data.BaseBean
import retrofit2.Retrofit
import retrofit2.converter.gson.GsonConverterFactory
import retrofit2.http.GET
import retrofit2.http.Url

data class UpdateInfo(
    @SerializedName(value = "versionCode", alternate = ["version_code"])
    val versionCode: Long? = null,
    @SerializedName(value = "versionName", alternate = ["version_name"])
    val versionName: String? = null,
    @SerializedName(value = "downloadUrl", alternate = ["download_url", "url"])
    val downloadUrl: String? = null,
    @SerializedName(value = "sha256", alternate = ["fileHash", "hash"])
    val sha256: String? = null,
    val force: Boolean? = null,
    val changelog: String? = null
) : BaseBean()

data class UpdateEnvelope(
    val code: Int? = null,
    val msg: String? = null,
    val data: UpdateInfo? = null
) : BaseBean()

interface UpdateApi {

    @GET
    suspend fun check(@Url url: String): UpdateEnvelope

    companion object {
        fun create(): UpdateApi = Retrofit.Builder()
            .baseUrl(AppConfig.LOGIN_BASE_URL)
            .addConverterFactory(GsonConverterFactory.create())
            .build()
            .create(UpdateApi::class.java)
    }
}
