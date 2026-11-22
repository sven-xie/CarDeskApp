package com.sven.cardesk.core.text

import android.content.Context
import com.sven.cardesk.core.log.AppLog

/**
 * 繁体字 -> 简体字转换。
 *
 * 语音识别（华为在线 ASR / sherpa 本地 ASR / 系统 SpeechRecognizer）可能返回繁体文本，
 * 而快捷指令、应用名、地点名等关键词都用简体匹配，因此识别结果需要先统一转成简体。
 *
 * 映射表来自 OpenCC 的 TSCharacters.txt（逐字映射，多候选取首选简体字），
 * 放在 assets/chinese/t2s.txt，首次使用时加载并常驻内存。
 */
object TraditionalChineseConverter {

    private const val ASSET_PATH = "chinese/t2s.txt"

    @Volatile
    private var table: Map<Int, String>? = null

    /** 把文本中的繁体字逐个替换成简体字；没有变化时返回原字符串。 */
    fun toSimplified(context: Context, text: String): String {
        if (text.isEmpty()) return text
        val mapping = table ?: load(context.applicationContext)
        if (mapping.isEmpty()) return text

        var changed = false
        val builder = StringBuilder(text.length)
        var index = 0
        while (index < text.length) {
            val codePoint = text.codePointAt(index)
            val replacement = mapping[codePoint]
            if (replacement == null) {
                builder.appendCodePoint(codePoint)
            } else {
                builder.append(replacement)
                changed = true
            }
            index += Character.charCount(codePoint)
        }
        return if (changed) builder.toString() else text
    }

    private fun load(context: Context): Map<Int, String> {
        table?.let { return it }
        synchronized(this) {
            table?.let { return it }
            val loaded = runCatching {
                context.assets.open(ASSET_PATH).bufferedReader().useLines { lines ->
                    buildMap {
                        lines.forEach { line ->
                            if (line.isBlank() || line.startsWith("#")) return@forEach
                            val tab = line.indexOf('\t')
                            if (tab <= 0 || tab >= line.length - 1) return@forEach
                            val source = line.substring(0, tab)
                            val target = line.substring(tab + 1).trim()
                            if (source.isEmpty() || target.isEmpty()) return@forEach
                            put(source.codePointAt(0), target)
                        }
                    }
                }
            }.onFailure {
                AppLog.logW("TraditionalChineseConverter 加载映射表失败：${it.message}")
            }.getOrDefault(emptyMap())
            table = loaded
            AppLog.logI("TraditionalChineseConverter 繁体映射表加载完成 size=${loaded.size}")
            return loaded
        }
    }
}
