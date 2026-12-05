package com.sven.cardesk.account

import android.content.Intent
import com.sven.cardesk.R
import com.sven.cardesk.core.log.AppLog
import com.sven.cardesk.data.LoginStateChangedEvent
import com.sven.cardesk.dialog.AppDialogConfig
import com.sven.cardesk.dialog.AppDialogManager
import com.sven.cardesk.member.MemberStore
import com.sven.cardesk.utils.LifecycleUtils
import com.sven.cardesk.utils.Utils
import org.greenrobot.eventbus.EventBus
import java.util.concurrent.atomic.AtomicBoolean

/**
 * 登录态失效统一处理。
 *
 * 服务端返回 code=1001 时：
 * 1. 清理本地登录态与会员缓存；
 * 2. 全局只弹一次“登录已失效”提示；
 * 3. 引导用户重新登录。
 *
 * 所有需要登录的接口在拿到响应后统一调用 [handle]。
 */
object AuthExpiredHandler {

    private const val TOKEN_INVALID = 1001
    private const val DIALOG_TOKEN = "auth_expired_dialog"

    private val handling = AtomicBoolean(false)

    /** 是否是需要统一处理的登录失效错误。 */
    fun isTokenInvalid(code: Int?): Boolean = code == TOKEN_INVALID

    /**
     * 统一处理接口返回。
     *
     * @return true 表示该响应已按登录失效处理，调用方应直接返回。
     */
    fun handle(code: Int?, msg: String?): Boolean {
        if (!isTokenInvalid(code)) return false
        // 并发请求可能同时返回 1001，只处理一次。
        if (!handling.compareAndSet(false, true)) return true

        val context = Utils.getContext()
        val wasLoggedIn = LoginStore.isLoggedIn(context)
        LoginStore.clear(context)
        MemberStore.clear(context)
        // 通知设置页等界面立即刷新为未登录状态。
        EventBus.getDefault().post(LoginStateChangedEvent(false))
        AppLog.logW("AuthExpiredHandler 登录已失效，已清理本地登录态：$msg")

        if (wasLoggedIn) {
            showReloginDialog()
        } else {
            handling.set(false)
        }
        return true
    }

    /**
     * 同一账号在其它设备登录：清理当前设备登录态并引导重新登录。
     *
     * <p>服务端 getMemberInfo 返回 bindStatus != 0 时调用。</p>
     */
    fun handleDeviceConflict(): Boolean {
        if (!handling.compareAndSet(false, true)) return true

        val context = Utils.getContext()
        val wasLoggedIn = LoginStore.isLoggedIn(context)
        LoginStore.clear(context)
        MemberStore.clear(context)
        EventBus.getDefault().post(LoginStateChangedEvent(false))
        AppLog.logW("AuthExpiredHandler 账号已在其它设备登录，当前设备退出登录")

        if (wasLoggedIn) {
            showReloginDialog(
                titleRes = R.string.login_device_conflict_title,
                messageRes = R.string.login_device_conflict_message
            )
        } else {
            handling.set(false)
        }
        return true
    }

    /** 登录成功后调用，允许下一次 1001 再次触发提示。 */
    fun reset() {
        handling.set(false)
    }

    private fun showReloginDialog(
        titleRes: Int = R.string.login_expired_title,
        messageRes: Int = R.string.login_expired_message
    ) {
        val activity = LifecycleUtils.getTopFragmentActivity()
        if (activity == null) {
            // 当前没有可承载弹窗的 Activity（例如后台请求），只清理登录态。
            AppLog.logW("AuthExpiredHandler 当前没有前台 Activity，跳过登录失效弹窗")
            handling.set(false)
            return
        }
        activity.runOnUiThread {
            val token = AppDialogManager.showConfirm(
                activity,
                AppDialogConfig(
                    title = activity.getString(titleRes),
                    message = activity.getString(messageRes),
                    cancelText = activity.getString(R.string.login_expired_later),
                    confirmText = activity.getString(R.string.login_expired_relogin),
                    token = DIALOG_TOKEN
                ),
                onCancel = { handling.set(false) },
                onConfirm = {
                    handling.set(false)
                    activity.startActivity(Intent(activity, LoginActivity::class.java))
                },
                onDismiss = { handling.set(false) }
            )
            if (token.isEmpty()) {
                // Activity 正在销毁等场景无法展示弹窗，避免后续 1001 被永久忽略。
                handling.set(false)
            }
        }
    }
}
