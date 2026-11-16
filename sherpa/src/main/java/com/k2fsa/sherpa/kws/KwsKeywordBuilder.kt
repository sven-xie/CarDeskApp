package com.k2fsa.sherpa.kws

import android.content.Context
import net.sourceforge.pinyin4j.PinyinHelper
import net.sourceforge.pinyin4j.format.HanyuPinyinCaseType
import net.sourceforge.pinyin4j.format.HanyuPinyinOutputFormat
import net.sourceforge.pinyin4j.format.HanyuPinyinToneType
import net.sourceforge.pinyin4j.format.HanyuPinyinVCharType

/**
 * 把中文唤醒词转换成 sherpa-onnx KWS 需要的拼音 token。
 *
 * 例如：
 * `小伴小伴` -> `x iǎo b àn x iǎo b àn @小伴小伴`
 *
 * token 必须存在于 `kws/tokens.txt`，否则返回 null，由调用方提示用户。
 */
object KwsKeywordBuilder {

    const val DEFAULT_WAKE_WORD = "小伴小伴"
    const val DEFAULT_KEYWORDS = "x iǎo b àn x iǎo b àn @小伴小伴\n"

    private val INITIALS = listOf(
        "zh", "ch", "sh",
        "b", "p", "m", "f", "d", "t", "n", "l", "g", "k", "h",
        "j", "q", "x", "r", "z", "c", "s", "y", "w"
    )

    private val STRIP_REGEX = Regex(
        "[\\s，。！？、,.!?;；:：\"'“”‘’（）()【】\\[\\]{}<>《》…—\\-_/\\\\|~·]+"
    )

    private val pinyinFormat = HanyuPinyinOutputFormat().apply {
        caseType = HanyuPinyinCaseType.LOWERCASE
        toneType = HanyuPinyinToneType.WITH_TONE_MARK
        vCharType = HanyuPinyinVCharType.WITH_U_UNICODE
    }

    /** 去除空格 / 标点并转小写，得到可直接保存的唤醒词。 */
    fun sanitize(text: String): String = STRIP_REGEX.replace(text.trim().lowercase(), "")

    /** 返回可直接传给 KeywordSpotter.createStream() 的关键词字符串。 */
    fun build(context: Context, wakeWord: String): String? {
        val word = sanitize(wakeWord)
        if (word.isEmpty()) return null
        if (word == DEFAULT_WAKE_WORD) return DEFAULT_KEYWORDS

        val availableTokens = loadTokens(context) ?: return null
        val tokens = mutableListOf<String>()
        for (ch in word) {
            val pinyin = runCatching {
                PinyinHelper.toHanyuPinyinStringArray(ch, pinyinFormat)?.firstOrNull()
            }.getOrNull()?.lowercase()?.let(::normalizeToneMark) ?: return null
            if (pinyin.isBlank()) return null

            val initial = INITIALS.firstOrNull { pinyin.startsWith(it) }
            val final = if (initial != null) pinyin.substring(initial.length) else pinyin
            if (final.isBlank()) return null
            if (initial != null) {
                if (initial !in availableTokens) return null
                tokens += initial
            }
            if (final !in availableTokens) return null
            tokens += final
        }
        if (tokens.isEmpty()) return null
        return tokens.joinToString(" ") + " @$word\n"
    }

    /**
     * pinyin4j 的三声使用 breve（ă / ĕ / ĭ / ŏ / ŭ），
     * 而 KWS 模型的 tokens.txt 使用 caron（ǎ / ě / ǐ / ǒ / ǔ）。
     * 不转换会导致所有包含三声的自定义唤醒词都被判定为不支持。
     */
    private fun normalizeToneMark(pinyin: String): String = buildString(pinyin.length) {
        pinyin.forEach { ch ->
            append(
                when (ch) {
                    '\u0103' -> '\u01CE' // ă -> ǎ
                    '\u0115' -> '\u011B' // ĕ -> ě
                    '\u012D' -> '\u01D0' // ĭ -> ǐ
                    '\u014F' -> '\u01D2' // ŏ -> ǒ
                    '\u016D' -> '\u01D4' // ŭ -> ǔ
                    else -> ch
                }
            )
        }
    }

    fun isSupported(context: Context, wakeWord: String): Boolean =
        build(context, wakeWord) != null

    private fun loadTokens(context: Context): Set<String>? = runCatching {
        context.assets.open("kws/tokens.txt").bufferedReader().useLines { lines ->
            lines.mapNotNull { line ->
                line.substringBefore(' ').trim().takeIf { it.isNotEmpty() }
            }.toSet()
        }
    }.getOrNull()
}
