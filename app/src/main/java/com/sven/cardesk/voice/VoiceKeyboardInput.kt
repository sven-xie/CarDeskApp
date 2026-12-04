package com.sven.cardesk.voice

import android.content.Context
import com.sven.cardesk.core.log.AppLog
import com.sven.cardesk.core.system.AppClipboard
import com.sven.cardesk.orderassistant.OrderAccessibilityHelper
import com.sven.cardesk.orderassistant.OrderAccessibilityService
import com.sven.cardesk.superserver.ShizukuApiHelper
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull

/**
 * 语音快捷指令“键盘输入”的文本注入。
 *
 * <p>文本输入按两条链路执行：</p>
 * <ol>
 *   <li><b>shell 链路（主）</b>：MySuperServer 进程用 `IClipboard`（callingPackage
 *       显式传 `com.android.shell`）写剪贴板，再执行
 *       `input -d <displayId> keyevent 279`；ASCII 内容直接走
 *       `input -d <displayId> text`。这条链路不依赖目标应用的控件类型，WebView /
 *       Flutter 输入框也能粘贴。</li>
 *   <li><b>rootless 兜底</b>：MySuperServer 不可用时，APP 进程写剪贴板，再由
 *       无障碍服务在焦点输入框上执行 `ACTION_PASTE`。</li>
 * </ol>
 */
object VoiceKeyboardInput {

    /** 覆盖无障碍服务“已开启但未绑定”时 2.5s 的补偿重绑等待。 */
    private const val ACCESSIBILITY_READY_TIMEOUT_MS = 3_500L
    private const val ACCESSIBILITY_POLL_INTERVAL_MS = 80L

    /** CarPhoneExtention 的 keyCode == -2：字符 / 数字，走 `input text`。 */
    private const val KEYCODE_INPUT_TEXT = -2

    /** 其它 keyCode（< 0）：字符串，写剪贴板后 `input keyevent 279`。 */
    private const val KEYCODE_INPUT_STRING = -3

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
                    AppLog.logW("VoiceKeyboardInput 无障碍服务未就绪，无法定位输入窗口")
                    return@withContext "键盘输入暂不可用，请稍后再试"
                }
            }

            // 无障碍服务用于定位目标显示器；shell 不可用时才用它的 ACTION_PASTE 兜底。
            val displayId = service.findInputDisplayId()
//            if (displayId < 0) {
//                AppLog.logW("VoiceKeyboardInput 未找到可输入的显示器")
//                return@withContext "没有找到可输入的输入框，请先点击输入框"
//            }

            // 1) 主链路：MySuperServer shell 进程。写剪贴板后执行
            //    `input -d <displayId> keyevent 279`；ASCII 内容直接 `input text`。
            //    不受 WebView / Flutter 无障碍节点差异影响。
            val keyCode = if (isAsciiInput(content)) {
                KEYCODE_INPUT_TEXT
            } else {
                KEYCODE_INPUT_STRING
            }
            val queued = ShizukuApiHelper.keyboardInput(context, content, keyCode, displayId)
            if (queued) {
                AppLog.logI(
                    "VoiceKeyboardInput shell 输入已入队 displayId=$displayId " +
                            "keyCode=$keyCode content=$content"
                )
                return@withContext "已输入到输入框"
            }

            // 2) shell 不可用时的兜底：APP 进程写剪贴板 + 无障碍 ACTION_PASTE。
            //    写剪贴板不需要 root（Android 只限制后台读取），粘贴由目标应用
            //    执行，它在该虚拟屏上是焦点应用，读取不会被拦截。
            if (AppClipboard.writeText(context, content) && service.pasteToFocusedInput()) {
                AppLog.logI(
                    "VoiceKeyboardInput 无障碍粘贴成功 displayId=$displayId " +
                            "length=${content.length}"
                )
                return@withContext "已输入到输入框"
            }

            AppLog.logW("VoiceKeyboardInput 输入失败 displayId=$displayId")
            "键盘输入暂不可用，请稍后再试"
        }
    }

    /** `input text` 只能还原 ASCII 可打印字符。 */
    private fun isAsciiInput(text: String): Boolean =
        text.isNotEmpty() && text.all { it.code in 0x20..0x7E }

    /** 去掉识别文本中的标点，并清理首尾空白；纯标点时返回空串。 */
    private fun stripPunctuation(text: String): String =
        PUNCTUATION_REGEX.replace(text, "").trim()
}
