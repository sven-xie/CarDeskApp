package com.sven.cardesk.ui.settings

import android.content.Intent
import android.content.res.ColorStateList
import android.view.View
import android.widget.ImageView
import android.widget.TextView
import androidx.core.content.ContextCompat
import androidx.lifecycle.lifecycleScope
import com.bumptech.glide.Glide
import com.sven.cardesk.R
import com.sven.cardesk.account.LoginActivity
import com.sven.cardesk.account.LoginStore
import com.sven.cardesk.core.log.AppLog
import com.sven.cardesk.databinding.SettingsSectionAccountBinding
import com.sven.cardesk.dialog.AppDialogConfig
import com.sven.cardesk.dialog.AppDialogManager
import com.sven.cardesk.member.MemberPurchaseActivity
import com.sven.cardesk.member.MemberRepository
import com.sven.cardesk.member.MemberStore
import com.sven.cardesk.member.QrCodeGenerator
import com.sven.cardesk.ui.SettingsActivity
import com.sven.cardesk.utils.DisplayUtils
import com.sven.cardesk.widget.MaxHeightScrollView
import kotlinx.coroutines.launch

/**
 * 账号与会员设置分组。
 *
 * 负责登录态展示、头像加载、会员信息刷新、账号管理弹窗以及退出 / 注销流程。
 */
class AccountSettingsHelper(
    activity: SettingsActivity,
    private val binding: SettingsSectionAccountBinding
) : SettingsSectionHelper(activity) {

    private var memberRefreshing = false
    private var lastMemberRefreshAt = 0L

    fun setup() {
        updateAccount()
        binding.accountAction.setOnClickListener {
            AppLog.logI("SettingsActivity 跳转登录页")
            activity.startActivity(Intent(activity, LoginActivity::class.java))
        }
        binding.accountActionManager.setOnClickListener { showAccountManagement() }
        binding.memberQrButton.setOnClickListener { showMemberQr() }
        binding.memberBuyButton.setOnClickListener { showMemberPurchase() }
    }

    fun onResume() {
        updateAccount()
        refreshMemberInfo()
        refreshMemberConfig()
    }

    fun onLoginStateChanged(loggedIn: Boolean) {
        lastMemberRefreshAt = 0L
        updateAccount()
        if (loggedIn) {
            refreshMemberInfo()
        }
    }

    private fun updateAccount() {
        val loggedIn = LoginStore.isLoggedIn(activity)
        val nickname = LoginStore.nickname(activity)
        binding.memberPanel.visibility = if (loggedIn) View.VISIBLE else View.GONE
        updateAccountAvatar(loggedIn)
        if (loggedIn) {
            binding.accountName.text =
                nickname ?: activity.getString(R.string.settings_logged_in_as, "")
            binding.accountSubtitle.text =
                activity.getString(R.string.settings_account_logged_in_hint)
            binding.accountAction.text = activity.getString(R.string.settings_account_manage)
            binding.accountAction.backgroundTintList = ColorStateList.valueOf(
                ContextCompat.getColor(activity, R.color.card_surface_alt)
            )
            binding.accountAction.visibility = View.GONE
            binding.accountActionManager.text =
                activity.getString(R.string.settings_account_manage)
            binding.accountActionManager.visibility = View.VISIBLE
            updateMemberUi()
        } else {
            binding.accountName.text = activity.getString(R.string.settings_account_unlogged)
            binding.accountSubtitle.text = activity.getString(R.string.settings_account_hint)
            binding.accountAction.text = activity.getString(R.string.settings_login_wechat)
            binding.accountAction.backgroundTintList = ColorStateList.valueOf(
                ContextCompat.getColor(activity, R.color.common_main_btn_bg)
            )
            binding.accountAction.visibility = View.VISIBLE
            binding.accountActionManager.visibility = View.GONE
        }
    }

    private fun updateAccountAvatar(loggedIn: Boolean) {
        binding.accountAvatarBox.backgroundTintList = ColorStateList.valueOf(
            ContextCompat.getColor(
                activity,
                if (loggedIn) R.color.card_surface_alt else R.color.wechat_green
            )
        )
        loadAccountAvatar(binding.accountAvatarImage, loggedIn)
        binding.accountAvatarImage.visibility = View.VISIBLE
    }

    private fun loadAccountAvatar(
        target: ImageView,
        loggedIn: Boolean = LoginStore.isLoggedIn(activity)
    ) {
        val avatar = if (loggedIn) LoginStore.avatar(activity) else null
        val model: Any = if (avatar.isNullOrBlank()) {
            R.mipmap.ic_launcher
        } else {
            normalizeAvatarUrl(avatar)
        }
        Glide.with(activity)
            .load(model)
            .placeholder(R.mipmap.ic_launcher)
            .error(R.mipmap.ic_launcher)
            .fallback(R.mipmap.ic_launcher)
            .circleCrop()
            .into(target)
    }

    /** 微信头像可能是 http 地址，Android 9+ 默认禁止明文流量，统一升级为 https。 */
    private fun normalizeAvatarUrl(url: String): String {
        val trimmed = url.trim()
        return when {
            trimmed.startsWith("//") -> "https:$trimmed"
            trimmed.startsWith("http://") -> "https://${trimmed.removePrefix("http://")}"
            else -> trimmed
        }
    }

    private fun updateMemberUi() {
        val info = MemberStore.get(activity)
        binding.memberTimeValue.text = MemberStore.memberTimeText(activity, info)
        binding.memberBuyButton.setText(
            if (MemberStore.isPaid(info)) R.string.settings_member_renew
            else R.string.settings_member_buy
        )
        // showPayStatus=0 时不显示购买会员入口。
        binding.memberBuyButton.visibility =
            if (MemberRepository.showPayStatus(activity) == 1) View.VISIBLE else View.GONE
    }

    private fun refreshMemberInfo(force: Boolean = false, onUpdated: (() -> Unit)? = null) {
        if (!LoginStore.isLoggedIn(activity) || memberRefreshing) return
        val now = System.currentTimeMillis()
        if (!force && now - lastMemberRefreshAt < MEMBER_REFRESH_INTERVAL_MS) return
        memberRefreshing = true
        activity.lifecycleScope.launch {
            val info = MemberRepository.refresh(activity)
            memberRefreshing = false
            lastMemberRefreshAt = System.currentTimeMillis()
            if (info != null) {
                updateMemberUi()
            } else if (MemberStore.get(activity) == null) {
                binding.memberTimeValue.setText(R.string.settings_member_load_failed)
            }
            onUpdated?.invoke()
        }
    }

    /** 刷新配置中的 showPayStatus，用于决定是否展示购买会员入口。 */
    private fun refreshMemberConfig() {
        activity.lifecycleScope.launch {
            MemberRepository.refreshShowPayStatus(activity)
            if (!activity.isFinishing && !activity.isDestroyed) {
                updateMemberUi()
            }
        }
    }

    private fun showAccountManagement() {
        if (!LoginStore.isLoggedIn(activity)) {
            activity.startActivity(Intent(activity, LoginActivity::class.java))
            return
        }
        val nickname = LoginStore.nickname(activity)
            ?.takeIf { it.isNotBlank() }
            ?: activity.getString(R.string.settings_logged_in_as, "")
        val memberTimeText = MemberStore.memberTimeText(activity, MemberStore.get(activity))
        val qrUserName = LoginStore.userName(activity)
        AppDialogManager.showCustom(
            activity,
            AppDialogConfig(
                title = activity.getString(R.string.settings_account_manage),
                widthDp = 450,
                token = ACCOUNT_MANAGE_DIALOG_TOKEN
            ),
            content = { inflater, parent ->
                val view = inflater.inflate(
                    R.layout.dialog_account_management,
                    parent,
                    false
                )
                view.findViewById<MaxHeightScrollView>(R.id.accountManageScroll).maxHeight =
                    (activity.resources.displayMetrics.heightPixels * 0.62f).toInt()
                view.findViewById<TextView>(R.id.accountManageName).text = nickname
                val memberTimeView =
                    view.findViewById<TextView>(R.id.accountManageMemberTime)
                memberTimeView.text = memberTimeText
                refreshMemberInfo(force = true) {
                    memberTimeView.text = MemberStore.memberTimeText(
                        activity,
                        MemberStore.get(activity)
                    )
                }
                loadAccountAvatar(view.findViewById(R.id.accountManageAvatar))

                val qrImage = view.findViewById<ImageView>(R.id.accountManageQr)
                val qrUnavailable = view.findViewById<TextView>(R.id.accountManageQrUnavailable)
                val qrBitmap = if (qrUserName.isNullOrBlank()) {
                    null
                } else {
                    QrCodeGenerator.create(
                        qrUserName,
                        DisplayUtils.dip2px(activity, 130f)
                    )
                }
                if (qrBitmap != null) {
                    qrImage.setImageBitmap(qrBitmap)
                    qrUnavailable.visibility = View.GONE
                } else {
                    qrImage.setImageDrawable(null)
                    qrUnavailable.visibility = View.VISIBLE
                }
                view.findViewById<View>(R.id.accountActionDelete).setOnClickListener {
                    confirmDeleteAccount()
                }
                view.findViewById<View>(R.id.accountActionQuit).setOnClickListener {
                    confirmLogout()
                }
                view
            },
        )
    }

    private fun confirmLogout() {
        AppDialogManager.showConfirm(
            activity,
            AppDialogConfig(
                title = activity.getString(R.string.settings_logout),
                message = activity.getString(R.string.settings_logout_confirm),
                cancelText = activity.getString(android.R.string.cancel),
                confirmText = activity.getString(R.string.settings_logout)
            ),
            onConfirm = {
                AppLog.logI("SettingsActivity 用户确认退出登录")
                val token = LoginStore.token(activity)
                val userName = LoginStore.userName(activity)
                clearLocalAccount()
                if (!token.isNullOrBlank() && !userName.isNullOrBlank()) {
                    activity.lifecycleScope.launch {
                        MemberRepository.logout(token = token, userName = userName)
                    }
                }
            }
        )
    }

    private fun confirmDeleteAccount() {
        AppDialogManager.showConfirm(
            activity,
            AppDialogConfig(
                title = activity.getString(R.string.settings_account_delete_confirm_title),
                message = activity.getString(R.string.settings_account_delete_confirm_message),
                cancelText = activity.getString(android.R.string.cancel),
                confirmText = activity.getString(R.string.settings_account_delete)
            ),
            onConfirm = {
                AppLog.logI("SettingsActivity 用户确认注销账号")
                AppDialogManager.dismiss(ACCOUNT_MANAGE_DIALOG_TOKEN)
                activity.lifecycleScope.launch {
                    val success = MemberRepository.deleteAccount(activity)
                    if (success) {
                        clearLocalAccount()
                        toast(activity.getString(R.string.settings_account_delete_success))
                    } else if (LoginStore.isLoggedIn(activity)) {
                        // 1001 已由 AuthExpiredHandler 统一弹窗引导重新登录，避免重复提示。
                        toast(activity.getString(R.string.settings_account_delete_failed))
                    }
                }
            }
        )
    }

    private fun clearLocalAccount() {
        AppDialogManager.dismiss(ACCOUNT_MANAGE_DIALOG_TOKEN)
        LoginStore.clear(activity)
        MemberStore.clear(activity)
        lastMemberRefreshAt = 0L
        updateAccount()
    }

    private fun showMemberQr() {
        val userName = LoginStore.userName(activity)
        if (userName.isNullOrBlank()) {
            toast(activity.getString(R.string.settings_member_login_required))
            return
        }
        val nickname = LoginStore.nickname(activity)
            ?.takeIf { it.isNotBlank() }
            ?: activity.getString(R.string.settings_member_qr_title)
        AppDialogManager.showCustom(
            activity,
            AppDialogConfig(
                title = activity.getString(R.string.settings_member_qr_title),
                widthDp = 420
            ),
            content = { inflater, parent ->
                val view = inflater.inflate(R.layout.dialog_member_qr, parent, false)
                view.findViewById<TextView>(R.id.memberQrName).text = nickname
                val size = DisplayUtils.dip2px(activity, 170f)
                val bitmap = QrCodeGenerator.create(userName, size)
                if (bitmap != null) {
                    view.findViewById<ImageView>(R.id.memberQrImage).setImageBitmap(bitmap)
                }
                view
            }
        )
    }

    private fun showMemberPurchase() {
        val info = MemberStore.get(activity)
        // 购买页支付成功后返回设置页时立即刷新会员状态。
        lastMemberRefreshAt = 0L
        MemberPurchaseActivity.start(activity, MemberStore.isPaid(info))
    }

    private companion object {
        const val ACCOUNT_MANAGE_DIALOG_TOKEN = "settings_account_manage"
        const val MEMBER_REFRESH_INTERVAL_MS = 15_000L
    }
}
