package com.sven.cardesk.privileged

import android.content.Context
import android.os.SystemClock
import android.view.KeyCharacterMap
import android.view.KeyEvent
import com.sven.cardesk.core.log.AppLog
import com.sven.cardesk.core.system.AppClipboard
import com.sven.cardesk.core.system.HiddenApiAccess
import com.sven.cardesk.userservice.UserTouchHelper
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors

/**
 * 系统签名模式下的输入注入与键盘输入。
 *
 * <p>系统签名模式下 MyUserService 仍在 APP 进程内，但 shell 的 `input`
 * 命令无法以 APP uid 执行；这里用 INJECT_EVENTS + UserTouchHelper 提供等价
 * 的键盘注入。</p>
 */
object InProcessInputHelper {

    private const val TAG = "InProcessInputHelper"

    private const val KEYCODE_PASTE = 279

    private val keyboardExecutor: ExecutorService =
        Executors.newSingleThreadExecutor { runnable ->
            Thread(runnable, "InProcessKeyboardInput").apply { isDaemon = true }
        }

    /**
     * 与 shell `input` 等价的应用内实现：
     * - ASCII 文本：KeyCharacterMap 生成 KeyEvent 并逐键注入；
     * - 中文 / 复杂文本：写剪贴板后注入 KEYCODE_PASTE；
     * - 纯按键：注入对应 KeyEvent。
     */
    fun keyboardInput(
        context: Context,
        text: String,
        keyCode: Int,
        displayId: Int
    ): Boolean {
        if (displayId < 0) return false
        val content = text
        if (content.isEmpty() && keyCode < 0) return false
        keyboardExecutor.execute {
            runCatching {
                when {
                    content.isNotEmpty() && isAsciiInput(content) -> typeAscii(content, displayId)
                    content.isNotEmpty() -> pasteText(context, content, displayId)
                    keyCode >= 0 -> pressKey(keyCode, displayId)
                }
            }.onFailure {
                AppLog.logW(
                    "$TAG keyboardInput 失败 displayId=$displayId keyCode=$keyCode " +
                            "length=${content.length}: ${it.message}"
                )
            }
        }
        return true
    }

    private fun typeAscii(text: String, displayId: Int): Boolean {
        val charMap = KeyCharacterMap.load(KeyCharacterMap.VIRTUAL_KEYBOARD)
        val events = runCatching { charMap.getEvents(text.toCharArray()) }.getOrNull()
        if (events.isNullOrEmpty()) {
            // 某些字符无法映射成按键：退回剪贴板粘贴，保证输入不丢。
            return pasteText(null, text, displayId)
        }
        HiddenApiAccess.allow()
        for (event in events) {
            if (!UserTouchHelper.injectInputEvent(event, displayId)) return false
        }
        AppLog.logI("$TAG keyboardInput ASCII displayId=$displayId length=${text.length}")
        return true
    }

    private fun pasteText(context: Context?, text: String, displayId: Int): Boolean {
        val appContext = context
            ?: runCatching { com.sven.cardesk.utils.Utils.getContext() }.getOrNull()
            ?: return false
        if (!AppClipboard.writeText(appContext, text)) {
            AppLog.logW("$TAG keyboardInput 写剪贴板失败 length=${text.length}")
            return false
        }
        val pasted = pressKey(KEYCODE_PASTE, displayId)
        AppLog.logI("$TAG keyboardInput paste displayId=$displayId success=$pasted")
        return pasted
    }

    private fun pressKey(keyCode: Int, displayId: Int): Boolean {
        HiddenApiAccess.allow()
        val now = SystemClock.uptimeMillis()
        val down = KeyEvent(now, now, KeyEvent.ACTION_DOWN, keyCode, 0)
        val up = KeyEvent(now, now, KeyEvent.ACTION_UP, keyCode, 0)
        return UserTouchHelper.injectInputEvent(down, displayId) &&
                UserTouchHelper.injectInputEvent(up, displayId)
    }

    private fun isAsciiInput(text: String): Boolean =
        text.isNotEmpty() && text.all { it.code in 0x20..0x7E }
}
