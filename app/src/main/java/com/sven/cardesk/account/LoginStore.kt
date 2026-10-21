package com.sven.cardesk.account

import android.content.Context

object LoginStore {

    private const val PREFS = "mycar_desk_login"
    private const val KEY_TOKEN = "token"
    private const val KEY_UNION_ID = "union_id"
    private const val KEY_OPEN_ID = "open_id"
    private const val KEY_NICKNAME = "nickname"
    private const val KEY_AVATAR = "avatar"

    private fun prefs(context: Context) =
        context.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)

    fun isLoggedIn(context: Context): Boolean = !token(context).isNullOrBlank()

    fun token(context: Context): String? = prefs(context).getString(KEY_TOKEN, null)

    fun unionId(context: Context): String? = prefs(context).getString(KEY_UNION_ID, null)

    fun nickname(context: Context): String? = prefs(context).getString(KEY_NICKNAME, null)

    fun avatar(context: Context): String? = prefs(context).getString(KEY_AVATAR, null)

    fun save(
        context: Context,
        token: String,
        unionId: String?,
        openId: String?,
        nickname: String?,
        avatar: String?
    ) {
        prefs(context).edit()
            .putString(KEY_TOKEN, token)
            .putString(KEY_UNION_ID, unionId)
            .putString(KEY_OPEN_ID, openId)
            .putString(KEY_NICKNAME, nickname)
            .putString(KEY_AVATAR, avatar)
            .apply()
    }

    fun clear(context: Context) {
        prefs(context).edit().clear().apply()
    }
}
