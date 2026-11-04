package com.sven.cardesk.dialog

import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import androidx.fragment.app.FragmentActivity
import com.sven.cardesk.utils.LifecycleUtils
import com.sven.cardesk.data.BaseBean
import java.util.UUID

/**
 * 全局提示弹窗管理类。
 *
 * 参考 CarPhoneExtention 的 CarConfirmFloatManager：整个 APP 统一通过这里弹窗，
 * 同时只保留一个提示弹窗，新弹窗会替换旧弹窗。底层使用 [AppDialogFragment]，
 * 因此可在桌面、全屏应用以及多窗口场景中使用。
 */
object AppDialogManager {

    private const val TAG_PREFIX = "app_confirm_dialog_"

    private data class Callbacks(
        val onCancel: (() -> Unit)? = null,
        val onConfirm: (() -> Unit)? = null,
        val onDismiss: (() -> Unit)? = null
    ) : BaseBean()

    private val callbacks = HashMap<String, Callbacks>()
    private val contentProviders = HashMap<String, (LayoutInflater, ViewGroup) -> View>()
    private val currentFragments = HashMap<String, AppDialogFragment>()

    /**
     * 显示标准提示弹窗（标题 / 正文 / 一或两个按钮）。
     *
     * @return 是否成功发起显示。
     */
    fun showConfirm(
        activity: FragmentActivity,
        config: AppDialogConfig,
        onCancel: (() -> Unit)? = null,
        onConfirm: (() -> Unit)? = null,
        onDismiss: (() -> Unit)? = null
    ): String = show(activity, config, null, onCancel, onConfirm, onDismiss)

    /**
     * 不传 Activity 的全局版本：自动使用 [LifecycleUtils] 获取当前最上面的 Activity。
     * 适合在工具类、Service、接单助手等无法直接拿到 Activity 的场景。
     */
    fun showConfirm(
        config: AppDialogConfig,
        onCancel: (() -> Unit)? = null,
        onConfirm: (() -> Unit)? = null,
        onDismiss: (() -> Unit)? = null
    ): String {
        val activity = LifecycleUtils.getTopFragmentActivity() ?: return ""
        return showConfirm(activity, config, onCancel, onConfirm, onDismiss)
    }

    /**
     * 显示带自定义内容的提示弹窗。
     *
     * [content] 会在弹窗内部创建内容 View（列表、输入框等），
     * 确认按钮回调里可以直接读取该 View 的状态。
     */
    fun showCustom(
        activity: FragmentActivity,
        config: AppDialogConfig,
        content: (LayoutInflater, ViewGroup) -> View,
        onCancel: (() -> Unit)? = null,
        onConfirm: (() -> Unit)? = null,
        onDismiss: (() -> Unit)? = null
    ): String = show(activity, config, content, onCancel, onConfirm, onDismiss)

    /** [showCustom] 的全局版本，自动使用当前最上面的 Activity。 */
    fun showCustom(
        config: AppDialogConfig,
        content: (LayoutInflater, ViewGroup) -> View,
        onCancel: (() -> Unit)? = null,
        onConfirm: (() -> Unit)? = null,
        onDismiss: (() -> Unit)? = null
    ): String {
        val activity = LifecycleUtils.getTopFragmentActivity() ?: return ""
        return showCustom(activity, config, content, onCancel, onConfirm, onDismiss)
    }

    /** 关闭当前弹窗。 */
    fun dismiss(token: String) {
        val fragment = currentFragments[token]
        fragment ?: return
        runCatching { fragment.dismissAllowingStateLoss() }
    }


    fun dismissAll() {
        for ((_, value) in currentFragments) {
            value.dismissAllowingStateLoss()
        }
    }

    fun isShowing(token: String): Boolean = currentFragments[token]?.isAdded == true

    // ---------------------------------------------------------------- 内部实现

    private fun show(
        activity: FragmentActivity,
        config: AppDialogConfig,
        content: ((LayoutInflater, ViewGroup) -> View)?,
        onCancel: (() -> Unit)?,
        onConfirm: (() -> Unit)?,
        onDismiss: (() -> Unit)?,
    ): String {
        if (activity.isFinishing || activity.isDestroyed) return ""
        // 与参考实现一致：同一时间只展示一个提示弹窗。

        val token = config.token

        dismiss(token)

        callbacks[token] = Callbacks(onCancel, onConfirm, onDismiss)
        if (content != null) {
            contentProviders[token] = content
        }

        val fragment = AppDialogFragment.newInstance(config, token)
        activity.supportFragmentManager
            .beginTransaction()
            .add(fragment, "$TAG_PREFIX$token")
            .commitAllowingStateLoss()
        currentFragments[token] = fragment
        return token
    }

    internal fun obtainContentView(
        token: String,
        inflater: LayoutInflater,
        parent: ViewGroup
    ): View? = contentProviders[token]?.invoke(inflater, parent)

    internal fun onDialogCancel(token: String) {
        callbacks[token]?.onCancel?.invoke()
    }

    internal fun onDialogConfirm(token: String) {
        callbacks[token]?.onConfirm?.invoke()
    }

    internal fun onDialogDismissed(token: String) {
        val dismissed = callbacks.remove(token)
        contentProviders.remove(token)
        currentFragments.remove(token)
        dismissed?.onDismiss?.invoke()
    }
}
