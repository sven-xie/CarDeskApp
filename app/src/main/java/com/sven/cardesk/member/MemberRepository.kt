package com.sven.cardesk.member

import android.content.Context
import android.provider.Settings
import com.google.gson.Gson
import com.sven.cardesk.account.LoginStore
import com.sven.cardesk.core.log.AppLog
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

object MemberRepository {

    private val gson = Gson()

    /** 每次调用重新创建，保证用户切换测试服务器后立即生效。 */
    private fun api(): MemberApi = MemberApi.create()

    private fun phoneId(context: Context): String =
        Settings.Secure.getString(context.contentResolver, Settings.Secure.ANDROID_ID).orEmpty()

    /**
     * 拉取会员状态并写入本地缓存。
     * 返回 null 表示未登录、网络失败或服务端未返回有效数据。
     */
    suspend fun refresh(context: Context): MemberInfo? = withContext(Dispatchers.IO) {
        val token = LoginStore.token(context)
        val userName = LoginStore.userName(context)
        if (token.isNullOrBlank() || userName.isNullOrBlank()) {
            AppLog.w("MemberRepository 刷新会员信息跳过：未登录")
            return@withContext null
        }
        val envelope = runCatching {
            api().checkMember(
                token = token,
                request = MemberCheckRequest(
                    userName = userName,
                    phoneId = phoneId(context)
                )
            )
        }.onFailure {
            AppLog.w("MemberRepository 刷新会员信息失败：${it.message}")
        }.getOrNull()
        val info = envelope?.takeIf { it.code == 200 }?.data
        if (info == null) {
            AppLog.w("MemberRepository 刷新会员信息无效：code=${envelope?.code} msg=${envelope?.msg}")
            return@withContext null
        }
        MemberStore.save(context, info)
        AppLog.i("MemberRepository 会员信息已更新：memberTime=${info.memberTime} payStatus=${info.payStatus}")
        info
    }

    suspend fun loadConfig(): MemberConfig? = withContext(Dispatchers.IO) {
        val envelope = runCatching {
            api().getConfig(MemberEmptyRequest())
        }.onFailure {
            AppLog.w("MemberRepository 加载会员价格失败：${it.message}")
        }.getOrNull()
        val json = envelope?.takeIf { it.code == 200 }?.data
        if (json.isNullOrBlank()) {
            AppLog.w("MemberRepository 会员价格为空：code=${envelope?.code} msg=${envelope?.msg}")
            return@withContext null
        }
        runCatching { gson.fromJson(json, MemberConfig::class.java) }
            .onFailure { AppLog.w("MemberRepository 解析会员价格失败：${it.message}") }
            .getOrNull()
    }

    suspend fun createOrder(
        context: Context,
        price: MemberPrice,
        payType: Int,
        agentStatus: Int
    ): MemberOrderData? = withContext(Dispatchers.IO) {
        val token = LoginStore.token(context)
        val userName = LoginStore.userName(context)
        val priceId = price.id
        if (token.isNullOrBlank() || userName.isNullOrBlank() || priceId.isNullOrBlank()) {
            AppLog.w("MemberRepository 创建订单跳过：登录信息或价格为空")
            return@withContext null
        }
        val title = "车机投屏宝-" + MemberStore.priceTitle(context, price)
        val envelope = runCatching {
            api().createOrder(
                token = token,
                request = MemberOrderRequest(
                    body = title,
                    userName = userName,
                    priceId = priceId,
                    type = payType,
                    agentStatus = agentStatus
                )
            )
        }.onFailure {
            AppLog.w("MemberRepository 创建订单失败：${it.message}")
        }.getOrNull()
        val data = envelope?.takeIf { it.code == 200 }?.data
        if (data == null) {
            AppLog.w("MemberRepository 创建订单无效：code=${envelope?.code} msg=${envelope?.msg}")
        } else {
            AppLog.i("MemberRepository 创建订单成功：payType=$payType priceId=$priceId")
        }
        data
    }
}
