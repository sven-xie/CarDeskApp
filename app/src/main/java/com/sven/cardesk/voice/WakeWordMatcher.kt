package com.sven.cardesk.voice

/**
 * 唤醒词匹配。
 *
 * 华为在线识别在嘈杂环境 / 口音场景下可能输出同音字，
 * 这里先做“同音字归一化 + 标点去除”，再做包含匹配，
 * 既保证唤醒率，又通过固定四字短语降低误唤醒。
 */
object WakeWordMatcher {

    private val WAKE_PHRASE = VoiceAssistantConfig.WAKE_PHRASE

    /** 常见同音 / 近音误识别字归一化。 */
    private val CHAR_NORMALIZE = mapOf(
        // 你
        '您' to '你', '妮' to '你', '尼' to '你', '泥' to '你',
        // 好
        '号' to '好', '豪' to '好', '浩' to '好', '耗' to '好',
        // 小
        '晓' to '小', '筱' to '小',
        // 伴（只保留“小伴”最可能出现的同音字，避免把“小班/小胖”等误判为唤醒）
        '半' to '伴', '办' to '伴', '扮' to '伴', '拌' to '伴',
        '绊' to '伴', '瓣' to '伴', '版' to '伴', '邦' to '伴'
    )

    private val STRIP_REGEX = Regex(
        "[\\s，。！？、,.!?;；:：\"'“”‘’（）()【】\\[\\]{}<>《》…—\\-_/\\\\|~·]+"
    )

    data class Match(
        /** 唤醒词之后紧跟的内容，例如“你好小伴打开空调”里的“打开空调”。 */
        val tail: String
    )

    /** 仅去除空格 / 标点并转小写，用于保存用户自定义唤醒词。 */
    fun sanitize(text: String): String = STRIP_REGEX.replace(text.trim().lowercase(), "")

    /** 归一化为只包含汉字 / 字母 / 数字的紧凑文本（含同音字归一化）。 */
    fun normalize(text: String): String {
        val compact = sanitize(text)
        if (compact.isEmpty()) return ""
        val builder = StringBuilder(compact.length)
        for (ch in compact) {
            builder.append(CHAR_NORMALIZE[ch] ?: ch)
        }
        return builder.toString()
    }

    /**
     * 命中唤醒词时返回唤醒词后的剩余内容，否则返回 null。
     * 自定义唤醒词同样支持去除标点 / 空格的宽松匹配。
     */
    fun match(text: String, wakeWord: String = WAKE_PHRASE): Match? {
        val phrase = normalize(wakeWord)
        if (phrase.isEmpty()) return null
        val normalized = normalize(text)
        if (normalized.isEmpty()) return null
        val index = normalized.indexOf(phrase)
        if (index < 0) return null
        return Match(tail = normalized.substring(index + phrase.length))
    }
}
