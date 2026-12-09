package com.sven.cardesk.orderassistant

import android.graphics.Rect
import com.sven.cardesk.core.log.AppLog
import com.sven.cardesk.data.BaseBean
import com.sven.cardesk.order.MyCarConfigBean
import com.sven.cardesk.order.MyRobotOrderHelper
import com.sven.cardesk.order.MyRobotOrderRuleBean
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.roundToInt

enum class PhoneTailDirection { FRONT, BACK }

data class PhoneTailPrompt(
    val direction: PhoneTailDirection,
    val text: String
)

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
    private val rulesByType: MutableMap<Int, MutableList<String>> = mutableMapOf()

    /** 后台 my_car_config.robotPackageNameList 下发的接单 App 包名。 */
    @Volatile
    var robotPackageList: List<String> = emptyList()
        private set

    init {
        updateRulesByConfig(null, null)
    }

    fun updateRulesByConfig(myCarConfigBean: MyCarConfigBean?) {
        updateRulesByConfig(
            myCarConfigBean?.robotOrderRules,
            myCarConfigBean?.robotPackageNameList
        )
    }

    fun updateRulesByConfig(
        robotOrderRules: List<MyRobotOrderRuleBean>?,
        robotPackageNameList: List<String>?
    ) {
        rulesByType.clear()
        MyRobotOrderRuleBean.getInitDataList().orEmpty().forEach { bean ->
            if (bean == null) return@forEach
            rulesByType[bean.type] = ArrayList(bean.ruleTexts.orEmpty())
        }
        robotOrderRules.orEmpty().forEach { bean ->
            if (bean == null) return@forEach
            val ruleTexts = rulesByType.getOrPut(bean.type) { mutableListOf() }
            bean.ruleTexts.orEmpty().forEach { text ->
                val value = text.trim()
                if (value.isNotEmpty() && !ruleTexts.contains(value)) {
                    ruleTexts.add(value)
                }
            }
        }
        robotPackageList = robotPackageNameList.orEmpty()
            .asSequence()
            .map { it.trim() }
            .filter { it.isNotEmpty() }
            .distinct()
            .toList()
        AppLog.logI(
            "OrderTextRules updateRulesByConfig " +
                    "ruleTypes=${rulesByType.mapValues { it.value.size }} " +
                    "robotPackageList=$robotPackageList"
        )
    }

    private fun ruleKeywords(type: Int): List<String> =
        rulesByType[type] ?: emptyList()

    // 顺序很重要：行程状态规则先于听单规则检查，与原实现一致。
    private val bottomRules: List<Rule>
        get() = listOf(
            OrderTypes.TYPE_ARRIVE_END,
            OrderTypes.TYPE_START_NEW_ORDER,
            OrderTypes.TYPE_LISTENING,
            OrderTypes.TYPE_NEED_START_LISTEN
        ).map { Rule(it, ruleKeywords(it)) }

    private val confirmPrefixes = listOf("自动", "继续", "仍要", "确认", "确定")

    /** 手机尾号页关键字。规则库沿用 MyRobotOrderRuleBean 中 type=1 的配置。 */
    private const val PHONE_RULE_TYPE = 1
    private val phoneRuleTexts: List<String>
        get() = ruleKeywords(PHONE_RULE_TYPE)
    private val phoneKeywordTexts = listOf("手机号", "手机尾号", "电话号码")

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
        "白动" to "自动",
        "输人" to "输入"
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
     */
    fun classify(
        packageName: String,
        lines: List<OrderTextGroup>,
        bitmapWidth: Int,
        bitmapHeight: Int,
        width: Int,
        height: Int,
        expectType: Int,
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

        return classifyBottom(packageName, scaled, width, height, fromType)
    }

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

    /** 判断一行文本是否在提示输入手机号 / 尾号。 */
    fun isPhonePromptText(text: String): Boolean {
        val raw = chineseOnly(text)
        if (raw.isBlank()) return false
        if (phoneKeywordTexts.any { raw.contains(it) }) return true
        return phoneRuleTexts.any { keyword ->
            val rule = chineseOnly(keyword)
            rule.isNotBlank() && containsOrdered(raw, rule)
        }
    }

    /**
     * 自动巡检时的强关键字：必须明确出现“尾号 / 手机号”，
     * 避免行程页上的“联系乘客 / 电话”按钮被误判成尾号输入页。
     */
    private fun isStrongPhoneTailText(text: String): Boolean {
        val raw = chineseOnly(text)
        return raw.contains("手机尾号") || raw.contains("手机号")
    }

    /**
     * 识别手机尾号提示页：查找“手机 / 尾号”等关键字，并判断需要输入前两位还是后两位。
     *
     * 大多数平台使用“手机号后四位”，因此找不到明确的“前 / 后”时默认取后两位。
     */
    fun classifyPhoneTailPrompt(
        groups: List<OrderTextGroup>,
        requireTailKeyword: Boolean = false
    ): PhoneTailPrompt? {
        val promptGroups = groups.filter { group ->
            isPhonePromptText(group.text) &&
                    (!requireTailKeyword || isStrongPhoneTailText(group.text))
        }
        if (promptGroups.isEmpty()) return null
        val promptText = promptGroups.joinToString(" ") { it.text }
        val direction = detectPhoneDirection(promptText) ?: run {
            val auxiliary = groups.asSequence()
                .flatMap { it.lines.asSequence() }
                .map { it.text }
                .firstOrNull { it.contains("位") && (it.contains("前") || it.contains("后")) }
            auxiliary?.let { detectPhoneDirection(it) }
        } ?: PhoneTailDirection.BACK
        return PhoneTailPrompt(direction, promptGroups.first().text)
    }

    /** 优先匹配“后X位 / 前X位”，没有时再按单个“后 / 前”判断。 */
    private fun detectPhoneDirection(text: String): PhoneTailDirection? {
        val compact = text.replace(" ", "")
        return when {
            Regex("后.{0,2}位").containsMatchIn(compact) -> PhoneTailDirection.BACK
            Regex("前.{0,2}位").containsMatchIn(compact) -> PhoneTailDirection.FRONT
            compact.contains("后") -> PhoneTailDirection.BACK
            compact.contains("前") -> PhoneTailDirection.FRONT
            else -> null
        }
    }

    /**
     * 在整页 OCR 结果中定位数字键盘的按键坐标。
     *
     * 数字键盘按顺序排列：1~9 从上到下、从左到右填满 3 列，0 位于最后一行的中间。
     * 即使 OCR 只识别到部分数字，也会根据数字顺序和已知按键坐标推算其余按键位置，
     * 最终返回 0~9 全部十个数字的坐标。
     */
    fun locateNumericKeypad(
        groups: List<OrderTextGroup>,
        width: Int,
        height: Int,
        minDetectedKeys: Int = 1
    ): Map<Char, Rect>? {
        if (width <= 0 || height <= 0) return null
        data class Candidate(val digit: Char, val rect: Rect)

        fun columnOf(digit: Char): Int =
            if (digit == '0') 1 else (digit - '1') % 3

        fun rowOf(digit: Char): Int =
            if (digit == '0') 3 else (digit - '1') / 3

        val candidates = ArrayList<Candidate>()
        for (group in groups) {
            for (line in group.lines) {
                val digit = parseKeypadDigit(line.text) ?: continue
                val rect = line.rect
                if (rect.width() <= 0 || rect.height() <= 0) continue
                if (rect.height() > height * 0.30f) continue
                if (rect.width() > width * 0.45f) continue
                if (rect.centerY() < height * 0.30f) continue
                candidates.add(Candidate(digit, Rect(rect)))
            }
        }
        if (candidates.isEmpty()) return null

        // 数字键盘通常集中在一段纵向区域内，用中位 Y 过滤掉页面顶部 / 底部的零散数字。
        val sortedYs = candidates.map { it.rect.centerY() }.sorted()
        val medianY = sortedYs[sortedYs.size / 2]
        val cluster = candidates.filter { abs(it.rect.centerY() - medianY) <= height * 0.25f }

        // 同一数字只保留面积最大的候选，降低页面其它位置同数字文本的干扰。
        val best = HashMap<Char, Candidate>()
        for (candidate in cluster) {
            val previous = best[candidate.digit]
            val candidateArea = candidate.rect.width() * candidate.rect.height()
            val previousArea = previous?.let { it.rect.width() * it.rect.height() } ?: 0
            if (candidateArea > previousArea) {
                best[candidate.digit] = candidate
            }
        }
        if (best.isEmpty()) return null
        // 自动巡检时要求至少识别到多个真实按键，避免页面上的价格 / 时间等零散数字
        // 被推算成一个并不存在的数字键盘。
        if (best.size < minDetectedKeys.coerceAtLeast(1)) return null

        val known = best.values.toList()
        val avgWidth = known.map { it.rect.width() }.average().toFloat()
        val avgHeight = known.map { it.rect.height() }.average().toFloat()

        fun estimatePitch(
            indexOf: (Char) -> Int,
            centerOf: (Candidate) -> Float
        ): Float? {
            val pitches = ArrayList<Float>()
            for (i in known.indices) {
                for (j in i + 1 until known.size) {
                    val indexDiff = indexOf(known[j].digit) - indexOf(known[i].digit)
                    if (indexDiff == 0) continue
                    val pitch = (centerOf(known[j]) - centerOf(known[i])) / indexDiff
                    if (pitch > 1f) pitches.add(pitch)
                }
            }
            if (pitches.isEmpty()) return null
            pitches.sort()
            return pitches[pitches.size / 2]
        }

        val columnPitch = estimatePitch(::columnOf) { it.rect.centerX().toFloat() }
        val rowPitch = estimatePitch(::rowOf) { it.rect.centerY().toFloat() }
        // 只识别到一行或一列时没有足够间距数据，用页面宽度 / 文字高度做兜底估算。
        val finalColumnPitch = columnPitch
            ?: (rowPitch?.div(0.68f))
            ?: (width / 3f).coerceAtLeast(avgWidth * 2f).coerceAtLeast(1f)
        val finalRowPitch = rowPitch
            ?: (finalColumnPitch * 0.68f).coerceAtLeast(avgHeight * 2f).coerceAtLeast(1f)

        // 根据已识别的按键反推 3 列 × 4 行网格的原点。
        fun median(values: List<Float>): Float {
            val sorted = values.sorted()
            return sorted[sorted.size / 2]
        }

        val originX = median(known.map {
            it.rect.centerX() - columnOf(it.digit) * finalColumnPitch
        })
        val originY = median(known.map {
            it.rect.centerY() - rowOf(it.digit) * finalRowPitch
        })

        val halfWidth = (avgWidth * 0.9f).coerceAtLeast(2f)
        val halfHeight = (avgHeight * 0.9f).coerceAtLeast(2f)
        val inferred = ('0'..'9').associate { digit ->
            val centerX = originX + columnOf(digit) * finalColumnPitch
            val centerY = originY + rowOf(digit) * finalRowPitch
            digit to Rect(
                (centerX - halfWidth).roundToInt(),
                (centerY - halfHeight).roundToInt(),
                (centerX + halfWidth).roundToInt(),
                (centerY + halfHeight).roundToInt()
            )
        }
        if (best.size >= 10) {
            // 全部数字都识别到时直接使用 OCR 的实际坐标。
            return best.mapValues { Rect(it.value.rect) }
        }
        // 未识别到的数字使用顺序推算坐标，已识别到的仍优先使用实际坐标。
        val result = HashMap<Char, Rect>(inferred)
        best.forEach { (digit, candidate) ->
            result[digit] = Rect(candidate.rect)
        }
        return result
    }

    /** 识别数字键盘上的单个按键，兼容“1 ABC”这种带字母的按键。 */
    private fun parseKeypadDigit(text: String): Char? {
        val value = text.trim()
        if (value.length == 1 && value[0] in '0'..'9') return value[0]
        if (value.length !in 2..7) return null
        val first = value.first()
        if (first !in '0'..'9') return null
        val rest = value.drop(1).trim()
        if (rest.isEmpty()) return first
        return first.takeIf {
            rest.all { ch ->
                ch in 'A'..'Z' || ch in 'a'..'z' ||
                        ch == '+' || ch == '*' || ch == '#' || ch.isWhitespace()
            }
        }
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
}
