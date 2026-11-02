package com.sven.cardesk.member

import android.content.Context
import com.google.gson.Gson
import com.sven.cardesk.R
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * 会员状态本地缓存。
 * 服务端 checkMyCarOrder 返回后写入，设置页 / 购买页读取后立即展示。
 */
object MemberStore {

    private const val PREFS = "cardesk_member"
    private const val KEY_INFO = "member_info"
    private const val FOREVER_THRESHOLD_MS = 1000L * 60 * 60 * 24 * 365 * 10

    private val gson = Gson()

    private fun prefs(context: Context) =
        context.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)

    fun save(context: Context, info: MemberInfo) {
        prefs(context).edit()
            .putString(KEY_INFO, gson.toJson(info))
            .apply()
    }

    fun get(context: Context): MemberInfo? {
        val json = prefs(context).getString(KEY_INFO, null) ?: return null
        return runCatching { gson.fromJson(json, MemberInfo::class.java) }.getOrNull()
    }

    fun clear(context: Context) {
        prefs(context).edit().clear().apply()
    }

    fun now(info: MemberInfo): Long = maxOf(info.currentTime, System.currentTimeMillis())

    fun isForever(info: MemberInfo?): Boolean {
        info ?: return false
        if (info.memberTime <= 0) return false
        return info.memberTime > now(info) + FOREVER_THRESHOLD_MS
    }

    fun isActive(info: MemberInfo?): Boolean {
        info ?: return false
        if (info.memberTime <= 0) return false
        return info.memberTime > now(info)
    }

    /** 是否真实购买过会员（免费试用不算）。 */
    fun isPaid(info: MemberInfo?): Boolean = info?.payStatus == 1

    /**
     * 会员有效期文案：
     * - 未返回数据：加载中
     * - 未开通：未开通会员
     * - 永久：永久会员
     * - 已过期：已过期（yyyy-MM-dd）
     * - 正常：yyyy-MM-dd
     */
    fun memberTimeText(context: Context, info: MemberInfo?): String {
        info ?: return context.getString(R.string.settings_member_time_loading)
        if (info.memberTime <= 0) {
            return context.getString(R.string.settings_member_time_none)
        }
        if (isForever(info)) {
            return context.getString(R.string.settings_member_time_forever)
        }
        val date = SimpleDateFormat("yyyy-MM-dd", Locale.getDefault()).format(Date(info.memberTime))
        return if (info.memberTime > now(info)) {
            date
        } else {
            context.getString(R.string.settings_member_time_expired, date)
        }
    }

    fun priceTitle(context: Context, price: MemberPrice?): String {
        price ?: return ""
        return when (price.id) {
            "forever" -> context.getString(R.string.settings_member_price_forever)
            "year" -> context.getString(R.string.settings_member_price_year)
            "month3" -> context.getString(R.string.settings_member_price_month3)
            "month1" -> context.getString(R.string.settings_member_price_month1)
            else -> price.useTime?.takeIf { it.isNotBlank() } ?: price.id.orEmpty()
        }
    }
}
