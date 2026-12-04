package com.sven.cardesk.core.system

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import com.sven.cardesk.core.log.AppLog

/**
 * APP 进程内的系统剪贴板写入。
 *
 * <p>Android 10+ 的剪贴板限制只针对“后台读取”：没有焦点、不是默认输入法时
 * `getPrimaryClip()` 会返回 null。**写入没有任何焦点要求**——`ClipboardService`
 * 对 `OP_WRITE_CLIPBOARD` 直接放行，AppOps 默认也是 `MODE_ALLOWED`。因此
 * 普通 APP 不依赖 root / shell 就能写剪贴板。</p>
 *
 * <p>语音“键盘输入”的 rootless 链路：APP 进程写入剪贴板 → 无障碍服务在目标
 * 输入框上执行 `ACTION_PASTE`。粘贴动作由目标应用自己执行，此时它就是所在
 * 虚拟屏的焦点应用，读取剪贴板不会被拦截。</p>
 */
object AppClipboard {

    private const val LABEL = "cardesk_voice_input"

    /**
     * 把 [text] 写入系统剪贴板。
     *
     * @return true 表示 `setPrimaryClip` 调用成功（系统拒绝时会静默返回，
     *         不会抛异常；此时只能靠目标应用的粘贴结果判断是否真正生效）。
     */
    fun writeText(context: Context, text: String): Boolean {
        if (text.isEmpty()) return false
        val manager = context.getSystemService(ClipboardManager::class.java) ?: return false
        return try {
            manager.setPrimaryClip(ClipData.newPlainText(LABEL, text))
            true
        } catch (throwable: Throwable) {
            AppLog.logW(
                "AppClipboard 写入剪贴板失败 length=${text.length}: ${throwable.message}"
            )
            false
        }
    }
}
