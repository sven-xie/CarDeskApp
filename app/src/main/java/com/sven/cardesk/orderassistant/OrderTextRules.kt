package com.sven.cardesk.orderassistant

import android.graphics.Rect
import com.sven.cardesk.order.MyRobotOrderHelper
import com.sven.cardesk.order.MyRobotOrderRuleBean
import com.sven.cardesk.data.BaseBean
import kotlin.math.max

/**
 * 从 MyCar/CarPhoneExtention 移植的规则引擎。
 *
 * 引擎只需要文本行 + 边界。文本可能来自 OCR，也可能来自更快的无障碍快照，因此两条路径
 * 共用完全相同的判定规则。
 */
object OrderTextRules {

    private data class Rule(val type: Int, val keywords: List<String>) : BaseBean()

    /**
     * 规则关键字以复制过来的 [MyRobotOrderRuleBean] 为准
     * （与原助手通过 `MyRobotOrderRuleBean.getRuleDataList` 加载的是同一份规则）。
     */
    private val rulesByType: Map<Int, List<String>> by lazy {
        MyRobotOrderRuleBean.getRuleDataList(null).associate { it.type to it.ruleTexts }
    }

    private fun ruleKeywords(type: Int): List<String> =
        rulesByType[type] ?: emptyList()

    // 顺序很重要：行程状态规则先于听单规则检查，与原实现一致。
    private val bottomRules: List<Rule> by lazy {
        listOf(
            OrderTypes.TYPE_ARRIVE_END,
            OrderTypes.TYPE_START_NEW_ORDER,
            OrderTypes.TYPE_LISTENING,
            OrderTypes.TYPE_NEED_START_LISTEN
        ).map { Rule(it, ruleKeywords(it)) }
    }

    private val phoneRules: List<String> by lazy {
        ruleKeywords(OrderTypes.TYPE_PHONE_NUMBER)
    }

    private val confirmPrefixes = listOf("自动", "继续", "仍要", "确认", "确定")
    private val confirmWords = listOf("确认", "确定", "完成", "上车", "接到乘客", "开始行程")

    /** 仅保留中文，与原实现的关键字处理函数一致。 */
    private fun chineseOnly(text: String): String =
        text.replace(Regex("[^\\u4e00-\\u9fa5]"), "")

    fun containsOrdered(text: String, keywords: String): Boolean =
        MyRobotOrderHelper.isKeywordsInOrder(text, keywords)

    /**
     * OCR 经常混淆字形相近的字符。只有原始文本未匹配到规则时才会应用该映射，
     * 因此正确的字符串不会被破坏。
     */
    private val multiTypoMap = linkedMapOf(
        "休真" to "休息",
        "闺发" to "出发",
        "点出" to "点击",
        "约约" to "约",
        "服各" to "服务",
        "服冬" to "服务",
        "服处" to "服务",
        "服条" to "服务",
        "服久" to "服务",
        "休自" to "休息",
        "休白" to "休息",
        "山车" to "出车",
        "击车" to "出车",
        "自的地" to "目的地",
        "结來" to "结束",
        "目动" to "自动",
        "日动" to "自动",
        "白动" to "自动"
    )

    private val singleTypoMap = linkedMapOf(
        "己" to "已",
        "占" to "点",
        "胀" to "服",
        "脉" to "服",
        "肥" to "服",
        "胜" to "服",
        "肌" to "服",
        "肿" to "服",
        "按" to "接",
        "安" to "接",
        "妥" to "接",
        "这" to "达",
        "大" to "达",
        "太" to "达",
        "过" to "达",
        "至" to "到",
        "倒" to "到",
        "剑" to "到",
        "容" to "客",
        "各" to "客",
        "家" to "客",
        "乖" to "乘",
        "禾" to "乘",
        "女" to "收",
        "文" to "收",
        "改" to "收",
        "放" to "收",
        "东" to "车",
        "本" to "车",
        "术" to "车",
        "不" to "下",
        "丁" to "下",
        "钱" to "线",
        "浅" to "线",
        "体" to "休",
        "木" to "休",
        "甲" to "单",
        "申" to "单",
        "由" to "单",
        "既" to "即",
        "郎" to "即",
        "给" to "结",
        "洁" to "结",
        "日" to "目",
        "且" to "目",
        "白" to "的",
        "勺" to "的",
        "扔" to "仍",
        "耍" to "要",
        "没" to "设",
        "摸" to "模",
        "結" to "结",
        "©" to "",
        "更" to "",
        "里" to "",
        "卫" to "",
        "四" to "",
        "亚" to "",
        "回" to "",
        "巴" to "",
        "三" to ""
    )

    private fun fixText(text: String): String {
        var result = text
        for ((wrong, right) in multiTypoMap) {
            result = result.replace(wrong, right)
        }
        if (result.length <= 12) {
            for ((wrong, right) in singleTypoMap) {
                result = result.replace(wrong, right)
            }
        }
        return result
    }

    private fun matchesRule(text: String, keyword: String): Boolean {
        if (!containsOrdered(text, keyword)) return false
        return text.length - keyword.length <= 3
    }

    private fun matchRule(text: String, keyword: String): Boolean {
        val raw = chineseOnly(text)
        if (matchesRule(raw, keyword)) return true
        val fixed = fixText(raw)
        return fixed != raw && matchesRule(fixed, keyword)
    }

    private fun scaledRect(
        rect: Rect,
        width: Int,
        height: Int,
        bitmapWidth: Int,
        bitmapHeight: Int
    ): Rect {
        if (bitmapWidth <= 0 || bitmapHeight <= 0) return Rect(rect)
        val left = (rect.left * 1f / bitmapWidth * width).toInt()
        val top = (rect.top * 1f / bitmapHeight * height).toInt()
        val right = (rect.right * 1f / bitmapWidth * width).toInt()
        val bottom = (rect.bottom * 1f / bitmapHeight * height).toInt()
        return Rect(left, top, right, bottom)
    }

    /**
     * @param lines 位图坐标系中的文本分组（已按 Y 轴合并）
     * @param bitmapWidth/bitmapHeight 图像/文本空间的尺寸
     * @param width/height 逻辑显示尺寸
     * @param allowPhonePrompt 只有当前行程窗口可以触发手机尾号提示
     */
    fun classify(
        packageName: String,
        lines: List<OrderTextGroup>,
        bitmapWidth: Int,
        bitmapHeight: Int,
        width: Int,
        height: Int,
        expectType: Int,
        allowPhonePrompt: Boolean,
        fromType: Int,
    ): OrderClassification? {
        if (lines.isEmpty() || bitmapWidth <= 0 || bitmapHeight <= 0) return null
        val scaled = lines.map { group ->
            OrderTextGroup(
                group.text,
                group.lines.map { line ->
                    OrderTextLine(
                        line.text,
                        scaledRect(line.rect, width, height, bitmapWidth, bitmapHeight),
                        line.confidence
                    )
                }
            )
        }

        if (expectType == OrderTypes.TYPE_LISTENING ||
            expectType == OrderTypes.TYPE_NEED_START_LISTEN
        ) {
            classifyAgain(packageName, scaled, width, height, expectType)?.let { return it }
        }

//        if (allowPhonePrompt) {
//            classifyPhonePrompt(scaled, width, height)?.let { return it }
//        }

        return classifyBottom(packageName, scaled, width, height, fromType)
    }

//    /**
//     * 手机尾号识别。参考 PhoneRobotOrderHelper 的 isCapturePhoneNum 分支。
//     * [groups] 必须已经映射到目标（整帧显示）坐标系。
//     */
//    fun classifyPhonePrompt(
//        groups: List<OrderTextGroup>,
//        width: Int,
//        height: Int
//    ): OrderClassification? {
//        var orderClassification: OrderClassification? = null
//        for ((lineText, lines) in groups) {
//            if (orderClassification == null) {
//                for ((textStr, rect, confidence) in lines) {
//                    if (confidence < 0.4f) continue
//                    for (keyword in phoneRules) {
//                        if (containsOrdered(textStr, keyword)) {
//                            orderClassification = OrderClassification(
//                                OrderTypes.TYPE_PHONE_NUMBER,
//                                textStr,
//                                Rect(rect),
//                                OrderTypes.FROM_PHONE_NUMBER,
//                                ""
//                            )
//                        }
//                    }
//                }
//            } else {
//                if (lineText.contains("位")) {
//                    if (lineText.contains("前")) {
//                        orderClassification.tip = "-1"
//                        return orderClassification
//                    } else if (lineText.contains("后")) {
//                        orderClassification.tip = "-2"
//                        return orderClassification
//                    }
//                }
//            }
//        }
//        return null
//    }

    /**
     * 点击后的二次确认识别。参考 PhoneRobotOrderHelper 的 isAgainCheck 分支。
     * [groups] 必须已经映射到目标（整帧显示）坐标系。
     */
    fun classifyAgain(
        packageName: String,
        groups: List<OrderTextGroup>,
        width: Int,
        height: Int,
        expectClickType: Int
    ): OrderClassification? {
        for ((_, lines) in groups) {
            var maxRect = Rect()
            for ((_, rect) in lines) {
                if (rect.height() > maxRect.height()) maxRect = Rect(rect)
            }
            if (maxRect.height() <= 0) continue
            if (maxRect.centerY() < height * 0.45f) continue

            for ((textStr, rect, confidence) in lines) {
                if (confidence < 0.05f) continue
                val text = chineseOnly(textStr)
                if (text.isEmpty()) continue
                val fixed = fixText(text)

                if (expectClickType == OrderTypes.TYPE_LISTENING) {
                    val rule = bottomRules.first { it.type == OrderTypes.TYPE_LISTENING }
                    for (keyword in rule.keywords) {
                        if (matchesRule(text, keyword) || matchesRule(fixed, keyword)) {
                            if (text.contains("收车费")) {
                                continue
                            }
                            val hasConfirmPrefix = confirmPrefixes.any {
                                containsOrdered(text, it) || containsOrdered(fixed, it)
                            }
                            if (text.length - keyword.length <= 3 || hasConfirmPrefix) {
                                return OrderClassification(
                                    OrderTypes.TYPE_LISTENING,
                                    textStr,
                                    Rect(rect),
                                    OrderTypes.FROM_CHECK_AGAIN
                                )
                            }
                        }
                    }
                    if (packageName.startsWith(OrderTypes.PACKAGE_UCAR) &&
                        (containsOrdered(text, "临时小休") ||
                                containsOrdered(fixed, "临时小休"))
                    ) {
                        return OrderClassification(
                            OrderTypes.TYPE_LISTENING,
                            textStr,
                            Rect(rect),
                            OrderTypes.FROM_CHECK_AGAIN
                        )
                    }
                } else if (expectClickType == OrderTypes.TYPE_NEED_START_LISTEN) {
                    if (packageName.startsWith(OrderTypes.PACKAGE_UCAR) &&
                        (containsOrdered(text, "我要上线") ||
                                containsOrdered(fixed, "我要上线"))
                    ) {
                        return OrderClassification(
                            OrderTypes.TYPE_NEED_START_LISTEN,
                            textStr,
                            Rect(rect),
                            OrderTypes.FROM_CHECK_AGAIN
                        )
                    }
//                    val rule = bottomRules.first { it.type == OrderTypes.TYPE_NEED_START_LISTEN }
//                    for (keyword in rule.keywords) {
//                        if (matchesRule(text, keyword) || matchesRule(fixed, keyword)) {
//                            val hasConfirmPrefix = confirmPrefixes.any {
//                                containsOrdered(text, it) || containsOrdered(fixed, it)
//                            }
//                            if (text.length - keyword.length <= 3 || hasConfirmPrefix) {
//                                return OrderClassification(
//                                    OrderTypes.TYPE_NEED_START_LISTEN,
//                                    textStr,
//                                    Rect(rect),
//                                    OrderTypes.FROM_CHECK_AGAIN
//                                )
//                            }
//                        }
//                    }
                }
            }
        }
        return null
    }

    /**
     * 底部行程状态识别（整页识别也走这里）。参考 PhoneRobotOrderHelper 的底部状态分支。
     * [groups] 必须已经映射到目标（整帧显示）坐标系。
     */
    fun classifyBottom(
        packageName: String,
        groups: List<OrderTextGroup>,
        width: Int,
        height: Int,
        fromType: Int,
    ): OrderClassification? {
        // 底部导航/状态文本。分组从下往上检查，因为听单状态控件通常是最靠下的可操作元素。
        val bottomGroups = groups
            .filter { group ->
                group.lines.any { it.rect.centerY() >= height * 0.6f }
            }
            .sortedByDescending { group ->
                group.lines.maxOfOrNull { it.rect.centerY() } ?: 0
            }

        for ((_, lines) in bottomGroups) {
            // 神州出行使用状态开关，其文本不是普通按钮。
            if (packageName.startsWith(OrderTypes.PACKAGE_UCAR)) {
                for ((textStr, rect1) in lines) {
                    val text = chineseOnly(textStr)
                    if (text.contains("接单中") || text.contains("休息中")) {
                        val type = if (text.contains("接单中")) {
                            OrderTypes.TYPE_LISTENING
                        } else {
                            OrderTypes.TYPE_NEED_START_LISTEN
                        }
                        val rect = Rect(rect1)
                        val hit = Rect(
                            (width * 0.88f).toInt(),
                            rect.top,
                            (width * 0.94f).toInt(),
                            rect.bottom
                        )
                        return OrderClassification(
                            type,
                            textStr,
                            hit,
                            fromType
                        )
                    }
                }
            }

            for ((textStr, rect1, confidence) in lines) {
                if (confidence < 0.05f) continue
                val text = chineseOnly(textStr)
                if (text.isEmpty()) continue
                if (text.contains("收车费")) continue
                val fixed = if (text.length <= 12) fixText(text) else text

                for ((type, keywords) in bottomRules) {
                    for (keyword in keywords) {
                        val matched = matchesRule(text, keyword) ||
                                (fixed != text && matchesRule(fixed, keyword))
                        if (!matched) continue
                        var rect = Rect(rect1)
                        if (type == OrderTypes.TYPE_LISTENING) {
                            // 避开听单按钮左侧的雷达动画。
                            val minSize = max(minOf(rect.width(), rect.height()), 1)
                            rect = Rect(
                                (rect.right - minSize * 0.7f).toInt(),
                                rect.top,
                                rect.right,
                                rect.bottom
                            )
                        }
                        if (rect.width() <= 0 || rect.height() <= 0) continue
                        return OrderClassification(
                            type,
                            textStr,
                            rect,
                            fromType
                        )
                    }
                }
            }
        }

        // 对规则库中未收录文案的小平台的通用兜底。
        for ((_, lines) in bottomGroups) {
            for ((textStr, rect1, confidence) in lines) {
                if (confidence < 0.2f) continue
                val text = chineseOnly(textStr)
                if (text.startsWith("到达") && text.length <= 10) {
                    val rect = Rect(rect1)
                    return OrderClassification(
                        OrderTypes.TYPE_ARRIVE_END,
                        textStr,
                        rect,
                        fromType
                    )
                }
            }
        }
        return null
    }

    /**
     * 语音“完成 / 结束行程”后的兜底识别：整页查找恢复听单按钮。
     *
     * 行程结束后部分平台不会自动回到听单页，而是显示“继续接单 / 继续听单 / 继续出车”
     * 等按钮。这里只在页面下半部分查找，避免误点顶部的提示文字。
     */
    fun classifyResumeListen(
        groups: List<OrderTextGroup>,
        width: Int,
        height: Int
    ): OrderClassification? {
        if (groups.isEmpty()) return null
        val resumeKeywords = listOf(
            "继续接单", "继续听单", "继续出车", "继续上线",
            "重新接单", "重新听单", "重新出车", "重新上线"
        )
        val fallbackKeywords = listOf(
            "点击接单", "开始接单", "上线接单", "立即出车",
            "滑动出车", "开始听单",
            "到达目的地",
            "到达乘客终点",
            "到达约定终点",
            "到达下车点",
            "到达下车",
            "行程结束",
            "结束行程",
            "完成行程",
            "行程完成",
            "服务完成",
            "完成服务",
            "结束服务",
            "已到达",
            "服务结束"
        )
        val excluded = listOf("收车费", "听单中", "下线", "休息")

        val candidates = groups.flatMap { it.lines }
            .filter { it.confidence >= 0.05f }
            .filter { it.rect.centerY() >= height * 0.5f }
            .sortedByDescending { it.rect.centerY() }

        for ((text1, rect) in candidates) {
            val text = chineseOnly(text1)
            if (text.isEmpty() || excluded.any { text.contains(it) }) continue
            val fixed = if (text.length <= 12) fixText(text) else text
            for (keyword in resumeKeywords) {
                val matched = matchesRule(text, keyword) ||
                        (fixed != text && matchesRule(fixed, keyword))
                if (!matched) continue
                return OrderClassification(
                    OrderTypes.TYPE_NEED_START_LISTEN,
                    text1,
                    Rect(rect),
                    OrderTypes.FROM_RESUME_LISTEN,
                    keyword
                )
            }
        }

        for ((text1, rect) in candidates) {
            val text = chineseOnly(text1)
            if (text.isEmpty() || excluded.any { text.contains(it) }) continue
            val fixed = if (text.length <= 12) fixText(text) else text
            for (keyword in fallbackKeywords) {
                val matched = matchesRule(text, keyword) ||
                        (fixed != text && matchesRule(fixed, keyword))
                if (!matched) continue
                return OrderClassification(
                    OrderTypes.TYPE_NEED_START_LISTEN,
                    text1,
                    Rect(rect),
                    OrderTypes.FROM_RESUME_LISTEN,
                    keyword
                )
            }
        }
        return null
    }

    fun isConfirmWord(text: String): Boolean {
        val value = chineseOnly(text)
        return confirmWords.any { value.contains(it) }
    }

//    /**
//     * 查找手机尾号输入完成后出现的确认按钮。仅在预期处于手机尾号流程时调用，
//     * 因此无关的“确认”文本不会触发点击。
//     */
//    fun classifyPhoneConfirm(
//        groups: List<OrderTextGroup>,
//        bitmapWidth: Int,
//        bitmapHeight: Int,
//        width: Int,
//        height: Int
//    ): OrderClassification? {
//        for ((_, lines) in groups) {
//            for ((text1, rect1, confidence) in lines) {
//                if (confidence < 0.2f) continue
//                val text = chineseOnly(text1)
//                if (text.isEmpty() || text.length > 8) continue
//                if (!isConfirmWord(text)) continue
//                val rect = scaledRect(rect1, width, height, bitmapWidth, bitmapHeight)
//                if (rect.centerY() < height * 0.35f) continue
//                return OrderClassification(
//                    OrderTypes.TYPE_PHONE_NUMBER,
//                    text1,
//                    rect,
//                    OrderTypes.FROM_PHONE_NUMBER
//                )
//            }
//        }
//        return null
//    }
}
