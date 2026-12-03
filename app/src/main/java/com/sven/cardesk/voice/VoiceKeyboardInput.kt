package com.sven.cardesk.voice

import android.content.Context
import com.sven.cardesk.core.log.AppLog
import com.sven.cardesk.orderassistant.OrderAccessibilityHelper
import com.sven.cardesk.orderassistant.OrderAccessibilityService
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull

/**
 * 语音快捷指令“键盘输入”的文本注入。
 *
 * 识别到“键盘输入”后，把后面的内容写入目标 APP 当前获得焦点的输入框。
 * 中文无法通过 KeyEvent 直接输入，因此复用接单助手的无障碍服务：
 * 标准 EditText 用 ACTION_SET_TEXT，Flutter / WebView 等输入框用
 * shell 剪贴板 + ACTION_PASTE / KEYCODE_PASTE 兜底。
 * 无障碍服务未连接时先尝试自动开启，并在短时间等待系统完成绑定。
 */
object VoiceKeyboardInput {

    /** 覆盖无障碍服务“已开启但未绑定”时 2.5s 的补偿重绑等待。 */
    private const val ACCESSIBILITY_READY_TIMEOUT_MS = 3_500L
    private const val ACCESSIBILITY_POLL_INTERVAL_MS = 80L

    /** Unicode 标点符号：中英文逗号、句号、引号、括号、破折号等。 */
    private val PUNCTUATION_REGEX = Regex("\\p{P}+")

    /**
     * 把 [text] 写入当前焦点输入框。
     *
     * 语音识别结果常带句读标点，写入前统一去掉，只保留文字 / 数字。
     *
     * @return 可直接用于语音播报 / 灵动岛展示的提示文案。
     */
    suspend fun submit(context: Context, text: String): String {
        val content = stripPunctuation(text)
        if (content.isEmpty()) return "请说出要输入的内容"

        // 无障碍树遍历、shell 剪贴板写入和按键注入都可能阻塞，统一放到 IO 线程，
        // 避免语音助手在 THINKING 状态卡住主线程。
        return withContext(Dispatchers.IO) {
            var service = OrderAccessibilityService.instance
            if (service == null) {
                OrderAccessibilityHelper.ensureEnabled(context)
                service = withTimeoutOrNull(ACCESSIBILITY_READY_TIMEOUT_MS) {
                    var instance = OrderAccessibilityService.instance
                    while (instance == null) {
                        delay(ACCESSIBILITY_POLL_INTERVAL_MS)
                        instance = OrderAccessibilityService.instance
                    }
                    instance
                }
                if (service == null) {
                    AppLog.logW("VoiceKeyboardInput 无障碍服务未就绪，无法注入文本")
                    return@withContext "键盘输入暂不可用，请稍后再试"
                }
            }

            if (service.setTextToFocusedInput(content)) {
                AppLog.logI("VoiceKeyboardInput 语音键盘输入成功 length=${content.length}")
                "已输入到输入框"
            } else {
                AppLog.logW("VoiceKeyboardInput 未找到可输入的输入框")
                "没有找到可输入的输入框，请先点击输入框"
            }
        }
    }

    /** 去掉识别文本中的标点，并清理首尾空白；纯标点时返回空串。 */
    private fun stripPunctuation(text: String): String =
        PUNCTUATION_REGEX.replace(text, "").trim()
}
