package com.sven.cardesk.orderassistant

/**
 * 语音结果中的四位数字提取。
 *
 * 语音识别可能返回阿拉伯数字，也可能返回“一二三四”“幺二三四”等中文数字；
 * 这里统一转成阿拉伯数字，并要求整句话里只有四位数字，避免把电话号码、日期等
 * 更长的数字串误判成手机尾号。
 */
object OrderVoiceDigits {

    private val chineseDigits = mapOf(
        '零' to '0',
        '洞' to '0',
        '〇' to '0',
        '一' to '1',
        '幺' to '1',
        '壹' to '1',
        '二' to '2',
        '两' to '2',
        '贰' to '2',
        '三' to '3',
        '叁' to '3',
        '四' to '4',
        '肆' to '4',
        '五' to '5',
        '伍' to '5',
        '六' to '6',
        '陆' to '6',
        '七' to '7',
        '拐' to '7',
        '柒' to '7',
        '八' to '8',
        '捌' to '8',
        '九' to '9',
        '玖' to '9'
    )

    /** 提取连续四位数字；没有或数字总数不是四位时返回 null。 */
    fun extractFourDigits(text: String): String? {
        if (text.isBlank()) return null
        val normalized = buildString(text.length) {
            for (ch in text) {
                append(chineseDigits[ch] ?: ch)
            }
        }
        // 允许“1 2 3 4”这种被空格拆开的数字，但不合并其它字符。
        val compact = normalized.replace(Regex("(?<=\\d)\\s+(?=\\d)"), "")
        val runs = Regex("\\d+").findAll(compact).map { it.value }.toList()
        if (runs.isEmpty()) return null
        if (runs.sumOf { it.length } != 4) return null
        return runs.lastOrNull { it.length == 4 }
    }

    /**
     * 手机尾号页专用提取：允许用户说“后四位 1234 / 尾号 1234”，
     * 只要句子里存在连续四位数字就取最后一组，不再要求全句数字恰好四位。
     */
    fun extractTailDigits(text: String): String? {
        if (text.isBlank()) return null
        val normalized = buildString(text.length) {
            for (ch in text) {
                append(chineseDigits[ch] ?: ch)
            }
        }
        val compact = normalized.replace(Regex("(?<=\\d)\\s+(?=\\d)"), "")
        val runs = Regex("\\d+").findAll(compact).map { it.value }.toList()
        return runs.lastOrNull { it.length == 4 }
    }
}
