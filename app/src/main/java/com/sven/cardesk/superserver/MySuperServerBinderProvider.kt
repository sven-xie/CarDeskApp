package com.sven.cardesk.superserver

import android.content.ContentProvider
import android.content.ContentValues
import android.database.Cursor
import android.net.Uri
import android.os.Binder
import android.os.Bundle
import com.sven.cardesk.core.log.AppLog

/**
 * MySuperServer 把 Binder 回传给应用进程的入口。
 *
 * 服务端通过 IActivityManager#getContentProviderExternal 拿到本 Provider 后调用
 * `call("register_binder", ...)`。该方式与 CarPhoneExtention 的 MyBinderProvider 一致，
 * 也是 Shizuku 把 Binder 从 shell 进程传给普通应用的常用做法。
 */
class MySuperServerBinderProvider : ContentProvider() {

    override fun onCreate(): Boolean = true

    override fun call(method: String, arg: String?, extras: Bundle?): Bundle? {
        if (method != SuperServerConstants.METHOD_REGISTER_BINDER &&
            method != SuperServerConstants.METHOD_GET_STATUS
        ) {
            return null
        }

        val callerUid = Binder.getCallingUid()
        if (!MySuperServerClient.isTrustedUid(callerUid)) {
            AppLog.logW("MySuperServerBinderProvider 拒绝来自 uid=$callerUid 的请求")
            return null
        }

        if (method == SuperServerConstants.METHOD_GET_STATUS) {
            return Bundle().apply {
                putBoolean(
                    SuperServerConstants.KEY_CONNECTED,
                    MySuperServerClient.isConnected()
                )
            }
        }

        val binder = extras?.getBinder(SuperServerConstants.KEY_BINDER) ?: return null
        val token = extras.getString(SuperServerConstants.KEY_TOKEN)
        if (!MySuperServerClient.isTokenValid(token)) {
            AppLog.logW("MySuperServerBinderProvider 启动口令校验失败，uid=$callerUid")
            return null
        }

        AppLog.logI("MySuperServerBinderProvider 收到 MySuperServer Binder，uid=$callerUid")
        MySuperServerClient.onBinderRegistered(binder)
        return Bundle().apply {
            putBoolean(SuperServerConstants.KEY_SUCCESS, true)
        }
    }

    override fun query(
        uri: Uri,
        projection: Array<out String>?,
        selection: String?,
        selectionArgs: Array<out String>?,
        sortOrder: String?
    ): Cursor? = null

    override fun getType(uri: Uri): String? = null

    override fun insert(uri: Uri, values: ContentValues?): Uri? = null

    override fun delete(uri: Uri, selection: String?, selectionArgs: Array<out String>?): Int = 0

    override fun update(
        uri: Uri,
        values: ContentValues?,
        selection: String?,
        selectionArgs: Array<out String>?
    ): Int = 0
}
