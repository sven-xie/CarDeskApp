package com.sven.cardesk.privileged

import android.content.Context
import android.os.SystemClock
import android.view.InputDevice
import android.view.KeyCharacterMap
import android.view.KeyEvent
import com.sven.cardesk.core.log.AppLog
import com.sven.cardesk.core.system.AppClipboard
import com.sven.cardesk.core.system.HiddenApiAccess
import com.sven.cardesk.userservice.UserTouchHelper
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors

/**
 * 进程内输入注入与键盘输入。
 *
 * <p>系统签名模式下 MyUserService 在 APP 进程内运行，shell 的 `input`
 * 命令无法以 APP uid 执行；这里用 INJECT_EVENTS + UserTouchHelper 提供等价
 * 的键盘注入。MySuperServer 的 shell / root 进程也复用同一套直接注入逻辑，
 * 避免每个按键 / 字符都启动一次 `sh -c input ...` 子进程。</p>
 */
object InProcessInputHelper {

    private const val TAG = "InProcessInputHelper"

    private const val KEYCODE_PASTE = 279

    /** 按键按下到抬起的间隔；与 WindowInputHelper 的点击节奏一致。 */
    private const val KEY_TAP_DURATION_MS = 20L

    /**
     * 一次直接注入的结果。
     *
     * <p>[anyEventInjected] 为 true 表示已经有事件被 InputManager 接收，
     * 即使后续事件失败也不能再用 shell `input` 命令重试，否则会重复输入。</p>
     */
    class InjectResult(val success: Boolean, val anyEventInjected: Boolean)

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
        if (text.isEmpty() && keyCode < 0) return false
        val appContext = context.applicationContext ?: context
        keyboardExecutor.execute {
            val result = injectDirect(text, keyCode, displayId) { value ->
                AppClipboard.writeText(appContext, value)
            }
            if (!result.success) {
                AppLog.logW(
                    "$TAG keyboardInput 失败 displayId=$displayId keyCode=$keyCode " +
                            "length=${text.length} anyInjected=${result.anyEventInjected}"
                )
            }
        }
        return true
    }

    /**
     * 同步直接注入（调用方自行保证串行 / 在后台线程执行）。
     *
     * @param writeClipboard 写入系统剪贴板的实现：系统签名模式走 APP 进程，
     *                       shell / root 进程走 UserService 的剪贴板通道。
     */
    fun injectDirect(
        text: String,
        keyCode: Int,
        displayId: Int,
        writeClipboard: (String) -> Boolean
    ): InjectResult {
        if (displayId < 0) return InjectResult(success = false, anyEventInjected = false)
        if (text.isEmpty() && keyCode < 0) return InjectResult(
            success = false,
            anyEventInjected = false
        )
        return runCatching {
            when {
                text.isNotEmpty() && isAsciiInput(text) ->
                    typeAscii(text, displayId, writeClipboard)

                text.isNotEmpty() ->
                    pasteText(text, displayId, writeClipboard)

                keyCode >= 0 ->
                    pressKey(keyCode, displayId)

                else -> InjectResult(success = false, anyEventInjected = false)
            }
        }.getOrElse {
            AppLog.logW(
                "$TAG injectDirect error displayId=$displayId keyCode=$keyCode: ${it.message}"
            )
            InjectResult(success = false, anyEventInjected = false)
        }
    }

    private fun typeAscii(
        text: String,
        displayId: Int,
        writeClipboard: (String) -> Boolean
    ): InjectResult {
        val charMap = KeyCharacterMap.load(KeyCharacterMap.VIRTUAL_KEYBOARD)
        val events = runCatching { charMap.getEvents(text.toCharArray()) }.getOrNull()
        if (events.isNullOrEmpty()) {
            // 某些字符无法映射成按键：退回剪贴板粘贴，保证输入不丢。
            return pasteText(text, displayId, writeClipboard)
        }
        HiddenApiAccess.allow()
        var injectedCount = 0
        for (event in events) {
            // KeyCharacterMap 生成的事件 source 为 0（unknown）。部分输入框 /
            // WebView 只把 source=KEYBOARD 的事件当作按键处理，这里统一补上，
            // 与 shell `input text` 注入后的实际效果保持一致。
            event.source = InputDevice.SOURCE_KEYBOARD
            if (!UserTouchHelper.injectInputEvent(event, displayId)) {
                return InjectResult(false, injectedCount > 0)
            }
            injectedCount++
        }
        AppLog.logI(
            "$TAG keyboardInput ASCII displayId=$displayId length=${text.length} direct=true"
        )
        return InjectResult(success = true, anyEventInjected = true)
    }

    private fun pasteText(
        text: String,
        displayId: Int,
        writeClipboard: (String) -> Boolean
    ): InjectResult {
        if (!writeClipboard(text)) {
            AppLog.logW("$TAG keyboardInput 写剪贴板失败 length=${text.length}")
            return InjectResult(success = false, anyEventInjected = false)
        }
        val result = pressKey(KEYCODE_PASTE, displayId)
        AppLog.logI(
            "$TAG keyboardInput paste displayId=$displayId success=${result.success} direct=true"
        )
        return result
    }

    private fun pressKey(keyCode: Int, displayId: Int): InjectResult {
        HiddenApiAccess.allow()
        val now = SystemClock.uptimeMillis()
        // 与 WindowInputHelper.keyTap 保持一致：source=KEYBOARD + FLAG_FROM_SYSTEM。
        // 只带 keyCode 的 KeyEvent 在 WebView / 部分编辑器里不会被当作编辑快捷键，
        // 表现为中文剪贴板粘贴（KEYCODE_PASTE=279）/ 删除 / 回车没有反应。
        val down = buildKeyEvent(now, now, KeyEvent.ACTION_DOWN, keyCode)
        if (!UserTouchHelper.injectInputEvent(down, displayId)) {
            return InjectResult(success = false, anyEventInjected = false)
        }
        val up = buildKeyEvent(now, now + KEY_TAP_DURATION_MS, KeyEvent.ACTION_UP, keyCode)
        val upOk = UserTouchHelper.injectInputEvent(up, displayId)
        return if (upOk) InjectResult(success = true, anyEventInjected = true) else InjectResult(
            success = false,
            anyEventInjected = true
        )
    }

    private fun buildKeyEvent(
        downTime: Long,
        eventTime: Long,
        action: Int,
        keyCode: Int
    ): KeyEvent = KeyEvent(
        downTime,
        eventTime,
        action,
        keyCode,
        0,
        0,
        0,
        0,
        KeyEvent.FLAG_FROM_SYSTEM,
        InputDevice.SOURCE_KEYBOARD
    )

    private fun isAsciiInput(text: String): Boolean =
        text.isNotEmpty() && text.all { it.code in 0x20..0x7E }
}
