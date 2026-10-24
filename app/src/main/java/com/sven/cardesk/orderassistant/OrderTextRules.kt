package com.sven.cardesk.orderassistant

import android.graphics.Rect
import kotlin.math.max

/**
 * Rule engine ported from MyCar/CarPhoneExtention.
 *
 * The engine only needs text lines + bounds. Text may come from OCR or a faster accessibility
 * snapshot, so both paths share exactly the same judgement rules.
 */
object OrderTextRules {

    private data class Rule(val type: Int, val keywords: List<String>)

    // Order matters: trip state rules are checked before listening rules, matching the original.
    private val bottomRules = listOf(
        Rule(
            OrderTypes.TYPE_ARRIVE_END,
            listOf(
                "到达目的地", "到达乘客终点", "到达约定终点", "到达下车点", "到达下车",
                "行程结束", "结束行程", "完成行程", "行程完成", "服务完成", "完成服务",
                "结束服务", "已到达", "服务结束"
            )
        ),
        Rule(
            OrderTypes.TYPE_START_NEW_ORDER,
            listOf(
                "去接客户", "去接乘客", "接到乘客", "到达乘客起点", "到达约定地点",
                "到达上车地点", "到达上车起点", "到达上车点", "到达上车", "出发",
                "乘客已上车", "行程开始", "开始行程", "服务开始", "开始服务"
            )
        ),
        Rule(
            OrderTypes.TYPE_LISTENING,
            listOf("听单中点击可下线", "收车", "下线", "休息")
        ),
        Rule(
            OrderTypes.TYPE_NEED_START_LISTEN,
            listOf("滑动出车", "立即出车", "点击接单", "开始接单", "上线接单", "上线", "出车")
        )
    )

    private val phoneRules = listOf(
        "输入乘客手机",
        "尾号验证",
        "手机尾号后",
        "手机号后四位",
        "手机号验证"
    )

    private val confirmPrefixes = listOf("自动", "继续", "仍要", "确认", "确定")
    private val confirmWords = listOf("确认", "确定", "完成", "上车", "接到乘客", "开始行程")

    /** Chinese only, matching the original keyword helpers. */
    private fun chineseOnly(text: String): String =
        text.replace(Regex("[^\\u4e00-\\u9fa5]"), "")

    fun containsOrdered(text: String, keywords: String): Boolean {
        if (text.isEmpty() || keywords.isEmpty()) return false
        var lastIndex = -1
        for (ch in keywords) {
            val index = text.indexOf(ch, lastIndex + 1)
            if (index < 0) return false
            lastIndex = index
        }
        return true
    }

    /**
     * OCR frequently confuses visually similar characters. The map is only applied when the raw
     * text did not match a rule, so a correct string can never be damaged.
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
     * @param lines groups in bitmap coordinate space (already merged by Y axis)
     * @param bitmapWidth/bitmapHeight size of the image/text space
     * @param width/height logical display size
     * @param allowPhonePrompt only the active trip window may raise a phone-tail prompt
     */
    fun classify(
        packageName: String,
        lines: List<OrderTextGroup>,
        bitmapWidth: Int,
        bitmapHeight: Int,
        width: Int,
        height: Int,
        expectType: Int,
        allowPhonePrompt: Boolean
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

        if (allowPhonePrompt) {
            classifyPhonePrompt(scaled, width, height)?.let { return it }
        }

        return classifyBottom(packageName, scaled, width, height)
    }

    private fun classifyPhonePrompt(
        groups: List<OrderTextGroup>,
        width: Int,
        height: Int
    ): OrderClassification? {
        for (group in groups) {
            for (line in group.lines) {
                if (line.confidence < 0.4f) continue
                for (keyword in phoneRules) {
                    if (containsOrdered(line.text, keyword)) {
                        val tip = when {
                            group.text.contains("前方") || group.text.contains("前") ->
                                "乘客在您前方"

                            group.text.contains("后方") || group.text.contains("后") ->
                                "乘客在您后方"

                            else -> ""
                        }
                        return OrderClassification(
                            OrderTypes.TYPE_PHONE_NUMBER,
                            line.text,
                            Rect(line.rect),
                            OrderTypes.FROM_PHONE_NUMBER,
                            tip
                        )
                    }
                }
            }
        }
        return null
    }

    private fun classifyAgain(
        packageName: String,
        groups: List<OrderTextGroup>,
        width: Int,
        height: Int,
        expectType: Int
    ): OrderClassification? {
        for (group in groups) {
            var maxRect = Rect()
            for (line in group.lines) {
                if (line.rect.height() > maxRect.height()) maxRect = Rect(line.rect)
            }
            if (maxRect.height() <= 0) continue
            if (maxRect.centerY() < height * 0.45f) continue

            for (line in group.lines) {
                if (line.confidence < 0.05f) continue
                val text = chineseOnly(line.text)
                if (text.isEmpty()) continue
                val fixed = fixText(text)

                if (expectType == OrderTypes.TYPE_LISTENING) {
                    val rule = bottomRules.first { it.type == OrderTypes.TYPE_LISTENING }
                    for (keyword in rule.keywords) {
                        if (matchesRule(text, keyword) || matchesRule(fixed, keyword)) {
                            if (text.contains("收车费")) continue
                            val hasConfirmPrefix = confirmPrefixes.any {
                                containsOrdered(text, it) || containsOrdered(fixed, it)
                            }
                            if (text.length - keyword.length <= 3 || hasConfirmPrefix) {
                                return OrderClassification(
                                    OrderTypes.TYPE_LISTENING,
                                    line.text,
                                    Rect(line.rect),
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
                            line.text,
                            Rect(line.rect),
                            OrderTypes.FROM_CHECK_AGAIN
                        )
                    }
                } else {
                    if (packageName.startsWith(OrderTypes.PACKAGE_UCAR) &&
                        (containsOrdered(text, "我要上线") ||
                                containsOrdered(fixed, "我要上线"))
                    ) {
                        return OrderClassification(
                            OrderTypes.TYPE_NEED_START_LISTEN,
                            line.text,
                            Rect(line.rect),
                            OrderTypes.FROM_CHECK_AGAIN
                        )
                    }
                    val rule = bottomRules.first { it.type == OrderTypes.TYPE_NEED_START_LISTEN }
                    for (keyword in rule.keywords) {
                        if (matchesRule(text, keyword) || matchesRule(fixed, keyword)) {
                            val hasConfirmPrefix = confirmPrefixes.any {
                                containsOrdered(text, it) || containsOrdered(fixed, it)
                            }
                            if (text.length - keyword.length <= 3 || hasConfirmPrefix) {
                                return OrderClassification(
                                    OrderTypes.TYPE_NEED_START_LISTEN,
                                    line.text,
                                    Rect(line.rect),
                                    OrderTypes.FROM_CHECK_AGAIN
                                )
                            }
                        }
                    }
                }
            }
        }
        return null
    }

    private fun classifyBottom(
        packageName: String,
        groups: List<OrderTextGroup>,
        width: Int,
        height: Int
    ): OrderClassification? {
        // Bottom navigation / status text. Groups are checked from bottom to top because the
        // listening state control is normally the lowest actionable element.
        val bottomGroups = groups
            .filter { group ->
                group.lines.any { it.rect.centerY() >= height * 0.6f }
            }
            .sortedByDescending { group ->
                group.lines.maxOfOrNull { it.rect.centerY() } ?: 0
            }

        for (group in bottomGroups) {
            // 神州出行 uses a status switch; its text is not a regular button.
            if (packageName.startsWith(OrderTypes.PACKAGE_UCAR)) {
                for (line in group.lines) {
                    val text = chineseOnly(line.text)
                    if (text.contains("接单中") || text.contains("休息中")) {
                        val type = if (text.contains("接单中")) {
                            OrderTypes.TYPE_LISTENING
                        } else {
                            OrderTypes.TYPE_NEED_START_LISTEN
                        }
                        val rect = Rect(line.rect)
                        val hit = Rect(
                            (width * 0.88f).toInt(),
                            rect.top,
                            (width * 0.94f).toInt(),
                            rect.bottom
                        )
                        return OrderClassification(
                            type,
                            line.text,
                            hit,
                            OrderTypes.FROM_BOTTOM
                        )
                    }
                }
            }

            for (line in group.lines) {
                if (line.confidence < 0.05f) continue
                val text = chineseOnly(line.text)
                if (text.isEmpty()) continue
                if (text.contains("收车费")) continue
                val fixed = if (text.length <= 12) fixText(text) else text

                for (rule in bottomRules) {
                    for (keyword in rule.keywords) {
                        val matched = matchesRule(text, keyword) ||
                                (fixed != text && matchesRule(fixed, keyword))
                        if (!matched) continue
                        var rect = Rect(line.rect)
                        if (rule.type == OrderTypes.TYPE_LISTENING) {
                            // Avoid the radar animation on the left side of listening buttons.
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
                            rule.type,
                            line.text,
                            rect,
                            OrderTypes.FROM_BOTTOM
                        )
                    }
                }
            }
        }

        // Generic fallback for small platforms whose copy is not in the rules.
        for (group in bottomGroups) {
            for (line in group.lines) {
                if (line.confidence < 0.2f) continue
                val text = chineseOnly(line.text)
                if (text.startsWith("到达") && text.length <= 10) {
                    val rect = Rect(line.rect)
                    return OrderClassification(
                        OrderTypes.TYPE_ARRIVE_END,
                        line.text,
                        rect,
                        OrderTypes.FROM_BOTTOM
                    )
                }
            }
        }
        return null
    }

    fun isConfirmWord(text: String): Boolean {
        val value = chineseOnly(text)
        return confirmWords.any { value.contains(it) }
    }

    /**
     * Finds the confirmation button shown after the phone tail has been typed. Only called while
     * a phone-tail flow is expected, so unrelated "确认" texts cannot trigger a click.
     */
    fun classifyPhoneConfirm(
        groups: List<OrderTextGroup>,
        bitmapWidth: Int,
        bitmapHeight: Int,
        width: Int,
        height: Int
    ): OrderClassification? {
        for (group in groups) {
            for (line in group.lines) {
                if (line.confidence < 0.2f) continue
                val text = chineseOnly(line.text)
                if (text.isEmpty() || text.length > 8) continue
                if (!isConfirmWord(text)) continue
                val rect = scaledRect(line.rect, width, height, bitmapWidth, bitmapHeight)
                if (rect.centerY() < height * 0.35f) continue
                return OrderClassification(
                    OrderTypes.TYPE_PHONE_NUMBER,
                    line.text,
                    rect,
                    OrderTypes.FROM_PHONE_NUMBER
                )
            }
        }
        return null
    }
}
