package com.sven.cardesk.voice

import com.sven.cardesk.core.log.AppLog
import net.sourceforge.pinyin4j.PinyinHelper
import net.sourceforge.pinyin4j.format.HanyuPinyinCaseType
import net.sourceforge.pinyin4j.format.HanyuPinyinOutputFormat
import net.sourceforge.pinyin4j.format.HanyuPinyinToneType
import net.sourceforge.pinyin4j.format.HanyuPinyinVCharType
import java.util.concurrent.ConcurrentHashMap

/**
 * 快捷指令文本热词纠正。
 *
 * 华为在线 ASR 不支持自定义热词，识别结果里经常出现同音字（例如“打开”->“大凯”、
 * “接单助手”->“接单住手”）。这里先把识别文本和热词都转成不带声调的拼音，
 * 再把与热词同音 / 近音的片段替换成标准指令词，最后交给 [VoiceQuickCommandManager] 匹配。
 *
 * 只替换热词表中已登记的词，且要求拼音完全一致（长词允许 1～2 个近音字），
 * 避免把应用名、地点名等无关内容改坏。
 */
object VoiceCommandHotwordCorrector {

    private data class Hotword(
        val text: String,
        val pinyin: List<Set<String>>
    )

    private data class Candidate(
        val start: Int,
        val end: Int,
        val replacement: String,
        /** 2 = 拼音完全一致；1 = 允许范围内的近音。 */
        val quality: Int
    )

    private val pinyinFormat = HanyuPinyinOutputFormat().apply {
        caseType = HanyuPinyinCaseType.LOWERCASE
        toneType = HanyuPinyinToneType.WITHOUT_TONE
        vCharType = HanyuPinyinVCharType.WITH_V
    }

    private val pinyinCache = ConcurrentHashMap<Char, Set<String>>()

    private val hotwords: List<Hotword> by lazy {
        VoiceCommandHotwords.QUICK_COMMANDS
            .filter { it.length >= 2 }
            .distinct()
            .mapNotNull { word ->
                val pinyin = word.map { pinyinOf(it) }
                if (pinyin.any { it.isEmpty() }) {
                    null
                } else {
                    Hotword(word, pinyin)
                }
            }
    }

    /** 返回把同音 / 近音片段纠正为快捷指令热词后的文本。 */
    fun correct(text: String): String {
        if (text.length < 2 || hotwords.isEmpty()) return text

        val candidates = ArrayList<Candidate>()
        for (hotword in hotwords) {
            val length = hotword.text.length
            if (length > text.length) continue
            for (start in 0..text.length - length) {
                val quality = matchAt(text, start, hotword) ?: continue
                candidates += Candidate(
                    start = start,
                    end = start + length,
                    replacement = hotword.text,
                    quality = quality
                )
            }
        }
        if (candidates.isEmpty()) return text

        // 长词优先，其次拼音完全一致的优先，避免“退出应用”被短词“退出”拆开。
        candidates.sortWith(
            compareByDescending<Candidate> { it.end - it.start }
                .thenByDescending { it.quality }
                .thenBy { it.start }
        )

        val occupied = BooleanArray(text.length)
        val result = StringBuilder(text)
        var changed = false
        for (candidate in candidates) {
            if ((candidate.start until candidate.end).any { occupied[it] }) continue
            for (index in candidate.start until candidate.end) {
                occupied[index] = true
            }
            if (text.substring(candidate.start, candidate.end) != candidate.replacement) {
                result.replace(candidate.start, candidate.end, candidate.replacement)
                changed = true
            }
        }
        if (!changed) return text

        val corrected = result.toString()
        AppLog.logI("VoiceCommandHotwordCorrector 热词纠正：$text -> $corrected")
        return corrected
    }

    /**
     * 判断 [text] 从 [start] 开始的片段是否命中热词。
     *
     * @return 匹配质量；0 表示未命中。
     */
    private fun matchAt(text: String, start: Int, hotword: Hotword): Int? {
        var nearCount = 0
        for (offset in hotword.text.indices) {
            val actual = text[start + offset]
            val expected = hotword.text[offset]
            when {
                actual == expected -> Unit
                samePinyin(actual, expected) -> Unit
                nearPinyin(actual, expected) -> nearCount++
                else -> return null
            }
        }
        if (nearCount == 0) return 2
        return if (nearCount <= allowedNearCount(hotword.text.length)) 1 else null
    }

    /** 短词只接受同音字；长词才允许少量近音字，避免误改。 */
    private fun allowedNearCount(length: Int): Int = when {
        length < 4 -> 0
        length < 6 -> 1
        else -> 2
    }

    private fun samePinyin(actual: Char, expected: Char): Boolean {
        val actualPinyin = pinyinOf(actual)
        val expectedPinyin = pinyinOf(expected)
        if (actualPinyin.isEmpty() || expectedPinyin.isEmpty()) return false
        return actualPinyin.any { it in expectedPinyin }
    }

    private fun nearPinyin(actual: Char, expected: Char): Boolean {
        val actualPinyin = pinyinOf(actual)
        val expectedPinyin = pinyinOf(expected)
        if (actualPinyin.isEmpty() || expectedPinyin.isEmpty()) return false
        return actualPinyin.any { left ->
            expectedPinyin.any { right -> syllableDistance(left, right) <= 1 }
        }
    }

    private fun pinyinOf(char: Char): Set<String> = pinyinCache.getOrPut(char) {
        runCatching {
            PinyinHelper.toHanyuPinyinStringArray(char, pinyinFormat)
                ?.map { it.lowercase() }
                ?.filter { it.isNotBlank() }
                ?.toSet()
                .orEmpty()
        }.getOrDefault(emptySet())
    }

    /** 拼音音节编辑距离，只用于判断 guanbi / guanxi 这类近音。 */
    private fun syllableDistance(left: String, right: String): Int {
        if (left == right) return 0
        if (kotlin.math.abs(left.length - right.length) > 1) return 2
        var previous = IntArray(right.length + 1) { it }
        for (i in left.indices) {
            val current = IntArray(right.length + 1)
            current[0] = i + 1
            for (j in right.indices) {
                val cost = if (left[i] == right[j]) 0 else 1
                current[j + 1] = minOf(
                    current[j] + 1,
                    previous[j + 1] + 1,
                    previous[j] + cost
                )
            }
            previous = current
        }
        return previous[right.length]
    }
}
